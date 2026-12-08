package engine

import (
	"context"
	"errors"
	"fmt"
	"os"
	rdebug "runtime/debug"
	"sync"
	"sync/atomic"
	"time"

	wa "github.com/polymorfa/hypermeow"
	"github.com/polymorfa/hypermeow/proto/waCompanionReg"
	waStore "github.com/polymorfa/hypermeow/store"
	"github.com/polymorfa/hypermeow/store/sqlstore"
	waLog "github.com/polymorfa/hypermeow/util/log"
	"github.com/purpshell/meowcaller"
	"google.golang.org/protobuf/proto"
	_ "modernc.org/sqlite"
)

// reconnectWait is how long a send waits for a dropped connection to come back before it is tried
// anyway. The wait ends at once if the client disconnected on purpose.
const reconnectWait = 10 * time.Second

type loginCallback interface {
	OnQrCode(payload string)
	OnPairingCode(code string)
	OnConnected()
	OnOwnName(name string)
	OnOwnAbout(about string)
	OnLoggedOut(reason string)
	OnError(msg string)
	OnMessageStatus(messageID string, status string)
	OnMessage(chatJID string, senderJID string, messageID string, text string, timestamp int64, fromMe bool, quotedID string, quotedText string, senderPushName string, quotedSenderJID string)
	OnMediaMessage(chatJID string, senderJID string, messageID string, mediaType string, caption string, timestamp int64, fromMe bool, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, thumbnail []byte, quotedID string, quotedText string, quotedSenderJID string, senderPushName string, seconds int64)
	OnDocumentMessage(chatJID string, senderJID string, messageID string, caption string, fileName string, timestamp int64, fromMe bool, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, quotedID string, quotedText string, quotedSenderJID string, senderPushName string)
	OnAudioMessage(chatJID string, senderJID string, messageID string, timestamp int64, fromMe bool, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, seconds int64, ptt bool, waveform []byte, quotedID string, quotedText string, quotedSenderJID string, senderPushName string)
	OnStickerMessage(chatJID string, senderJID string, messageID string, timestamp int64, fromMe bool, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, animated bool, width int64, height int64, quotedID string, quotedText string, quotedSenderJID string, senderPushName string)
	OnFavoriteSticker(url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileLength int64, mimetype string, animated bool, width int64, height int64, fileSHA256 []byte)
	OnStatusMessage(statusID string, senderJID string, senderName string, timestamp int64, fromMe bool, mediaType string, text string, backgroundColor int64, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, thumbnail []byte)
	OnStatusViewed(statusID string, viewerJID string)
	OnHistoryContact(jid string, name string)
	OnHistoryChat(chatJID string, name string, unreadCount int64)
	OnHistorySync(syncType string, progress int64)
	OnOfflineSyncPreview(total, messages, notifications, receipts int64)
	OnOfflineSyncCompleted(count int64)
	OnContactName(jid string, name string)
	OnChatRead(chatJID string, timestamp int64)
	OnChatPresence(chatJID string, senderJID string, state string, media string)
	OnPresence(senderJID string, online bool, lastSeen int64)
	OnChannelEvent(kind string, jid string)
	OnUploadProgress(localID string, percent int64)

	OnMessageRevoked(chatJID string, messageID string, byJID string)
	OnMessagePinned(chatJID string, messageID string, pinned bool, pinnedAt int64, expiresAt int64)
	OnMessageForwarded(messageID string)
	OnReceiptInfo(messageID string, jid string, kind string, timestamp int64)
	OnChatState(chatJID string, kind string, value bool, timestamp int64)

	OnIncomingCall(callID string, peerJID string, isVideo bool, groupJID string, isGroup bool, timestamp int64, ring bool)
	OnCallStateChanged(callID string, phase string)
	OnCallAudioFrame(callID string, pcm []byte)
	OnCallEnded(callID string, reason string)

	OnOwnAvatarChanged(pictureID string, removed bool)
	OnPictureChanged(jid string, pictureID string, removed bool)

	OnCallVideoFrame(callID string, senderJID string, orientation int64, data []byte)
	OnCallVideoState(callID string, active bool, upgrade bool, orientation int64, raw int64)
	OnCallKeyframeRequest(callID string)
	OnCallPeerMuted(callID string, muted bool)
	OnCallReaction(callID string, emoji string, senderJID string, removed bool)
	OnCallParticipants(callID string, participantsJSON string)
	OnConnectionState(state string, reason string)
	OnDownloadProgress(name string, percent int64)
	OnGroupChange(groupJID string, changeJSON string, timestamp int64)
	OnMessageEdited(chatJID string, messageID string, senderJID string, fromMe bool, text string, timestamp int64)
	OnMessageReaction(chatJID string, messageID string, reactorJID string, fromMe bool, emoji string, timestamp int64)
	OnStickerReaction(chatJID string, targetID string, reactionID string, reactorJID string, timestamp int64, fromMe bool, url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64, mimetype string, animated bool, width int64, height int64)
	OnChatAction(chatJID string, messageID string, kind string, timestamp int64)
	OnStickerReupload(url string, directPath string, mediaKey []byte, fileEncSHA256 []byte, fileSHA256 []byte, fileLength int64)
	OnPollMessage(chatJID string, senderJID string, messageID string, question string, options string, selectableCount int64, timestamp int64, fromMe bool, quotedID string, quotedText string, quotedSenderJID string, senderPushName string)
	OnPollVote(chatJID string, pollID string, voterJID string, fromMe bool, selectedHashes string, timestamp int64)
}

type Client struct {
	mediaRetries       sync.Map
	inner              *wa.Client
	container          *sqlstore.Container
	mediaDir           string
	cb                 loginCallback
	sink               EventSink
	commits            commits
	history            historyWork
	historyDir         string
	commitTimeout      time.Duration
	log                waLog.Logger
	queue              *eventQueue
	lidCache           sync.Map
	callClient         *meowcaller.Client
	calls              sync.Map
	callsEnabled       atomic.Bool
	browserLogin       atomic.Bool
	closeOnce          sync.Once
	closed             atomic.Bool
	ctx                context.Context
	cancel             context.CancelFunc
	workerDone         chan struct{}
	background         sync.WaitGroup
	uploadCancels      sync.Map
	forwardIDs         sync.Map
	offerMeta          sync.Map
	ownNameSyncStarted atomic.Bool
	replyIDs           sync.Map
	stickerSounds      sync.Map
	// sentMedia holds sent photos and videos until the app collects them with TakeSentMedia.
	sentMedia sync.Map
	// linkPreviews holds received link previews until the app collects them with TakeLinkPreview.
	linkPreviews sync.Map
	// quotes holds the media messages described with SetQuotedMessage, by message ID.
	quotes sync.Map
	// addressing remembers each group's types.AddressingMode, by group JID.
	addressing      sync.Map
	downloadCancels sync.Map
	loginMu         sync.Mutex
	loginCancel     context.CancelFunc
	loginCtx        context.Context
}

func NewClient(dbPath, mediaDir string, cb EventSink, debug bool) (c *Client, err error) {
	// arm32 diagnostic: a Go panic in the engine used to kill the whole process
	// with no trace; turn it into a returned error so the app can show it.
	defer func() {
		if r := recover(); r != nil {
			c = nil
			err = fmt.Errorf("engine panic: %v\n%s", r, rdebug.Stack())
		}
	}()
	level := "WARN"
	if debug {
		level = "DEBUG"
	}

	logger := redactingLogger{inner: waLog.Stdout("Engine", level, false)}
	ctx := context.Background()
	container, err := sqlstore.New(ctx, "sqlite",
		"file:"+dbPath+"?_pragma=foreign_keys(1)&_pragma=busy_timeout(10000)"+
			"&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)"+
			"&_pragma=cache_size(-16000)&_pragma=temp_store(MEMORY)",
		logger)
	if err != nil {
		return nil, err
	}
	device, err := container.GetFirstDevice(ctx)
	if err != nil {
		_ = container.Close()
		return nil, err
	}

	waStore.DeviceProps.Os = proto.String("WhatsGo")
	waStore.DeviceProps.PlatformType = waCompanionReg.DeviceProps_ANDROID_PHONE.Enum()
	// Like WhatsApp Web: recent history when linking, older messages fetched from the phone on demand.
	waStore.DeviceProps.RequireFullSync = proto.Bool(false)
	waStore.DeviceProps.HistorySyncConfig.OnDemandReady = proto.Bool(true)
	waStore.DeviceProps.HistorySyncConfig.CompleteOnDemandReady = proto.Bool(true)

	clientCtx, cancel := context.WithCancel(ctx)
	c = &Client{
		inner:      wa.NewClient(device, logger.Sub("Client")),
		container:  container,
		mediaDir:   mediaDir,
		cb:         &protoEventAdapter{sink: cb},
		sink:       cb,
		log:        logger.Sub("Events"),
		ctx:        clientCtx,
		cancel:     cancel,
		workerDone: make(chan struct{}),
	}
	c.callsEnabled.Store(false)
	c.commitTimeout = commitTimeout
	c.historyDir = dbPath + "-history"
	c.history.download, c.history.finished = c.downloadHistory, c.confirmHistory
	c.queue = newEventQueue()
	go c.worker()
	// a message is confirmed to WhatsApp only once the app has stored it; the buffer keeps it
	// readable when it is delivered again
	c.inner.SynchronousAck = true
	c.inner.EnableDecryptedEventBuffer = true
	// history is downloaded here, so that it too is confirmed only once stored
	c.inner.ManualHistorySyncDownload = true
	c.inner.DisableManualHistorySyncReceipt = true
	c.inner.AddEventHandlerWithSuccessStatus(c.handleEventStatus)
	c.inner.EmitAppStateEventsOnFullSync = true
	c.inner.AddEventHandler(c.handleStickerEvent)
	c.initCallClient()
	c.useAndroidLogin()
	return c, nil
}

func (c *Client) worker() {
	defer close(c.workerDone)
	for {
		job, ok := c.queue.pop()
		if !ok {
			return
		}
		func() {
			defer func() {
				if r := recover(); r != nil {
					c.log.Errorf("callback panic: %v", r)
				}
			}()
			job()
		}()
	}
}

func (c *Client) emit(callback func()) bool {
	if c.closed.Load() {
		return false
	}
	return c.queue.enqueue(callback)
}

func (c *Client) Reconnect() error {
	if c.closed.Load() {
		return ErrClosed
	}
	if c.inner.IsConnected() {
		return nil
	}
	// Another caller, or the library's own retry, may connect between the check and the call.
	if err := c.inner.Connect(); err != nil && !errors.Is(err, wa.ErrAlreadyConnected) {
		return err
	}
	return nil
}

func (c *Client) IsLoggedIn() bool {
	return c.inner.Store.ID != nil
}

func (c *Client) Logout() error {
	if c.closed.Load() {
		return ErrClosed
	}
	var err error
	if c.inner.IsConnected() {
		ctx, cancel := c.operationContext(30 * time.Second)
		defer cancel()
		err = c.inner.Logout(ctx)
	} else if c.inner.Store.ID != nil {
		ctx, cancel := c.operationContext(30 * time.Second)
		defer cancel()
		err = c.container.DeleteDevice(ctx, c.inner.Store)
	}
	c.Close()
	if err == nil {
		err = os.RemoveAll(c.historyDir)
	}
	return err
}

func (c *Client) Close() {
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		c.cancel()
		c.CancelLogin()
		c.uploadCancels.Range(func(_, value any) bool { value.(context.CancelFunc)(); return true })
		c.downloadCancels.Range(func(_, value any) bool { value.(context.CancelFunc)(); return true })
		c.calls.Range(func(key, value any) bool {
			ac := value.(*activeCall)
			ac.stopAudio()
			if source := ac.source.Load(); source != nil {
				_ = source.Close()
			}
			_ = ac.call.Hangup()
			c.calls.Delete(key)
			return true
		})
		c.inner.Disconnect()
		c.queue.close()
		<-c.workerDone
		c.background.Wait()
		if c.container != nil {
			_ = c.container.Close()
		}
	})
}

func (c *Client) Disconnect() {
	c.inner.Disconnect()
}
