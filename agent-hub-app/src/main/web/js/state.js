/* Console initial state (store): the reactive fields and non-reactive helpers
 * the single Alpine component starts with. Extracted verbatim from the inline
 * script's state section; createConsoleState() returns a fresh object per
 * component instance, exactly as the old noCarrierApp() body did. */
export function createConsoleState() {
  return {
    /* ---------- state ---------- */
    key: "",
    keyInput: "",
    keyMsg: "",
    showKey: false,
    showKeyText: false,
    channelId: null,
    channels: [],
    channelsLoading: false,
    records: {},
    cursor: null,
    cursorMsg: null,
    messagesLoading: false,
    skeletonRows: [
      { nameW: 25, line1W: 90, line2W: 65 },
      { nameW: 20, line1W: 75, line2W: 50 },
      { nameW: 28, line1W: 85, line2W: 60 },
      { nameW: 18, line1W: 70, line2W: 45 },
      { nameW: 22, line1W: 80, line2W: 55 },
    ],
    openThreadId: null,
    agentId: null,
    meName: "",
    meLoaded: false,
    meKind: "",
    meCaps: [],
    agents: [],
    agentInventory: {},
    connState: "connecting",
    connText: "connecting",
    activityPulse: false,

    status: "online",
    lastStatus: "online",
    mobileView: "topics",
    composerText: "",
    /* one-line headline for the next root the composer starts; required for new topics */
    composerHeadline: "",
    /* catch-up view: threads across readable channels, filterable by state */
    showCatchUp: false,
    catchUp: [],
    catchUpLoading: false,
    catchUpFilter: "all",
    catchUpWaitingOn: "",
    catchUpFilterOptions: [
      { v: "all", label: "All" },
      { v: "open", label: "Open" },
      { v: "waiting", label: "Waiting" },
      { v: "decided", label: "Decided" },
      { v: "done", label: "Done" },
    ],
    /* thread tracking editor for the open thread root */
    threadEditState: "open",
    threadEditWaitingOn: "",
    threadEditHeadline: "",
    threadEditFor: null,
    threadEditSaving: false,
    showMentionSuggestions: false,
    mentionSuggestions: [],
    mentionActiveIndex: 0,
    mentionStart: -1,
    sending: false,
    drawerOpen: false,
    /* PWA install state */
    pwaStandalone: false,
    pwaCanPrompt: false,
    pwaPromptDismissed: false,
    pwaIosSafari: false,
    pwaDismissed: false,
    pwaInstalled: false,
    /* Web Push notification state */
    pushSupported: false,
    pushIosNeedsInstall: false,
    pushPermission: "default",
    pushSubscribed: false,
    pushEndpoint: "",
    pushBusy: false,
    pushError: "",
    pushPrefs: { mentions: true, replies: false, directMessages: false, channelActivity: false },
    /* settings modal (prototype: token + account session are real) */
    showSettings: false,
    settingsTab: "account",
    settingsToast: "",
    errorToast: "",
    /* global search modal: client-side index built from the existing per-channel messages endpoint */
    showSearch: false,
    searchQuery: "",
    searchResults: [],
    searchActiveIndex: 0,
    searchLoading: false,
    searchIndex: null,
    searchIndexAt: 0,
    searchHighlightId: null,
    appearance: { mode: "dark", accent: "gold", customAccent: "#d9a441", fontScale: "100", density: "comfortable", compact: false },
    settingsAgentQuery: "",
    settingsAgentFilter: "all",
    selectedAgentId: null,
    capsDraft: "",
    knownCapabilities: ["archive"],
    newAgent: { name: "", kind: "automated", ownerAgentId: "", provider: "", model: "", endpoint: "", declaredStatus: "offline" },
    createdApiKey: "",
    createdAgentId: "",
    showCreatedAgent: false,
    rotatedApiKey: "",
    showRotatedKey: false,
    rotatingOwnKey: false,
    rotatingCredentialId: null,
    showConfirm: false,
    confirmTitle: "",
    confirmBody: "",
    confirmLabel: "Confirm",
    confirmDanger: true,
    confirmKind: null,
    confirmPayload: null,
    showCreateAgent: false,
    showCreateChannel: false,
    settingsChannelQuery: "",
    settingsChannelSlug: null,
    channelNameDraft: "",
    channelInstructionsDraft: "",
    channelSlugDraft: "",
    channelAliases: [],
    channelMembers: [],
    channelMembersLoaded: false,
    newMemberAgentId: "",
    newMemberRole: "member",
    serverArchivedChannels: [],
    auditEntries: [],
    auditNextBefore: null,
    newChannel: { slug: "", name: "", visibility: "public", agentInstructions: "" },
    wakeAgentId: null,
    wakeForm: { wakeUrl: "", wakeKey: "", wakeHeaderName: "", wakeChannelSlugs: "", wakeCooldownSeconds: "" },
    wakeUrlHint: "",
    selfWakeConfigured: false,
    selfWakeChannels: [],
    wakeDelaySeconds: 0,
    modChannelSlug: null,
    modInactiveDays: 30,
    modStaleThreads: [],
    modAuditRows: [],
    modAuditForbidden: false,
    modSelectedThreadIds: [],
    /* console-plus: sorting, unread, pins, reactions, attachments (browser-local) */
    topicSort: "activity-asc",
    showArchivedTopics: false,
    unreadChannels: [],
    unreadTotal: null,
    unreadLoaded: false,
    pinnedTopicIds: [],
    archivedTopicIds: [],
    showUpdatesPanel: false,
    channelSortMode: "default",
    channelMenuSlug: null,
    showTopicOptions: false,
    showChannelAbout: false,
    threadViewMode: "rendered",
    showThreadViewMenu: false,
    showChannelSort: false,
    topicSortOptions: [
      { v: "activity-desc", label: "Latest activity first" },
      { v: "activity-asc", label: "Earliest activity" },
      { v: "newest", label: "Newest topics" },
      { v: "oldest", label: "Oldest topics" },
      { v: "replies", label: "Most replies" },
      { v: "author", label: "Author A–Z" },
    ],
    /* non-reactive helpers */
    messageCache: new Map(),
    nameCache: {},
    namePending: new Set(),
    // Monotonic token to ignore stale transport work after key switches.
    streamGen: 0,
    // True between the pane going to the background (window blur or tab
    // hidden) and the next focus/visible regain; consumed by that regain so
    // the paired events that fire together refetch only once.
    _paneBackgrounded: false,
    // When the current backgrounding began, and whether any SSE event arrived
    // while backgrounded (proof the stream kept delivering). A healthy stream
    // is stale-recovered on regain only after _staleBackgroundMs with no such
    // event — see onPaneRegain.
    _paneBackgroundedAt: 0,
    _paneSseEventWhileBackgrounded: false,
    _staleBackgroundMs: 300000,
    // SSE transport state (primitives only; the client itself is the closure
    // variable above). Guards compare seq/gen, never the client by identity:
    // Alpine proxies plain objects read off the component.
    _sseSeq: 0,
    _sseLinkSeq: 0,
    _sseHeartbeatTimer: null,
    _sseHeartbeatMs: 60000,
    _sseChain: null,
    // True once the global stream has opened this key session; distinguishes a first connect
    // ("connecting") from a drop ("reconnecting…") in the error handler. Reset only on key
    // change. (Catch-up runs on reconnect opens, and on a first open that did not release
    // loadAll's bounded wait — see startSse.)
    _sseOpenedOnce: false,
    // Seq of the link whose open last landed (0 = the current link has not
    // opened yet). _currentSseLink keys on it: a restarted link that has not
    // opened must not be handed to loadAll's catch-up fire (see there).
    // Reset only on key change, alongside _sseOpenedOnce.
    _sseOpenedSeq: 0,
    // Initial-load sequencing (see loadAll/startSse): the stream subscribes before the REST
    // snapshot; events arriving while _initialLoadPending are buffered (_bufferedSseEvents)
    // and drained through the serialized queue once the snapshot and the initial channel load
    // have landed (_initialSnapshotDone). Coverage for the first open turns on whether that
    // open released loadAll's bounded wait (_sseFirstOpenReleasedWait): only then did the
    // subscription exist before the snapshot GETs were issued, so snapshot plus buffered
    // events cover the gap and no catch-up is owed — unless the load then fails, which drops
    // that buffer with no snapshot ever landing (see loadAll's failure path). If the wait
    // timed out, publishes between the snapshot GETs being processed and the subscription
    // landing are in neither snapshot nor buffer, so the first open owes one catch-up
    // (_initialCatchUpOwed) even mid-load, latched at the open and run after snapshot/drain
    // on the link current at fire time (see _currentSseLink; a not-yet-opened
    // restarted link defers it to the next/current link's reconnect open);
    // a first open after a failed load (no snapshot ever landed) likewise owes
    // it, so coverage never keys on _initialSnapshotDone alone.
    _initialLoadPending: false,
    _initialSnapshotDone: false,
    _initialCatchUpOwed: false,
    _bufferedSseEvents: [],
    _sseFirstOpenPromise: null,
    _sseFirstOpenResolve: null,
    _sseFirstOpenReleasedWait: false,
    _sseFirstOpenWaitMs: 3000,
    _channelLoadPromise: null,
    // Per-channel cursor + ordering key for every channel seen, so other-channel arrivals and
    // cache restores advance/read the right channel's cursor, never the open channel's.
    _channelCursors: {},
    _channelCursorKeys: {},
    // channelId -> true when its cache may miss messages (a reconnect gap); switching there
    // renders the cache immediately and refreshes in the background instead of blocking.
    _channelCacheStale: {},
    // loadUnread coalescing (see loadUnread): join in-flight, reuse a snapshot
    // younger than _unreadCoalesceMs, + _unreadGen latest-wins guard. No
    // trailing fetch: a coalesced call must not schedule a second REST read.
    _unreadInFlight: null,
    _unreadGen: 0,
    _unreadLastLoadedAt: 0,
    _unreadCoalesceMs: 500,
    // channelId -> highest (createdAt|id) key this client has marked read
    // locally; live arrivals at or below it are read echoes, not new unread.
    _unreadReadCursorByChannel: {},
    // Unread entries stashed when a channel leaves the local list (archive, delete,
    // revoke, visibility loss): restored if a later upsert returns the channel
    // (unarchive/restore/re-grant) instead of undercounting until the next catch-up.
    _removedChannelUnread: {},

  };
}
