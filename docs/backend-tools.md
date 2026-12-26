# AI Phone backend tools

Review draft · One continuing in-memory backend thread, wake-only event consumption, backend-agent tools · No runtime changes

## Agent boundary

| Owner | Responsibilities |
|---|---|
| Frontend agent | Conversation, live audio and optional video, interruption, native MOSS delegation and cancellation, clarification, and speaking approved results. Its function registry stays empty. |
| Backend agent | Own delegated objectives, the function registry and interest decisions. Consume permitted events, plan, call tools, verify results and report each objective independently. |
| Backend host | Manage lifecycle and transport. No tool API, tool selection or knowledge of watch semantics. |
| Android | Own permissions, app allowlists, lock state, media controls, one-shot reads, subscriptions and device actions. Check policy again at delivery and execution. |

Keep the two existing Canary hosts. Preserve the ordered MOSS transcript and delegation path through `on_event`. Perception events enter the backend separately. They do not consume transcripts or create synthetic user delegations. Speculation may propose calls but cannot execute any tool, including reads.

[Session composition](../src/lib.rs) installs the phone tools only for the Android backend. Speculation uses a tool-free model request.

Omit web search. The [MOSS Live reference](https://platform.moss.cn/docs/reference/moss-live/) describes simple web search under its hosted sandbox and describes client delegation separately. We use client delegation. Do not promise web results or silently switch executors.

## First review set

Contracts below describe model-visible arguments and results. Names follow the existing PascalCase convention. The backend agent's tool adapter validates each call against an active delegation or an explicitly authorized interest during an active session. The execution context supplies authority. A model-supplied ID alone grants nothing. Host roles do not invoke tools or expose them as host actions.

Every phone tool also requires the current delegation ID in `delegation_id`.

| Tool | Arguments | Successful result | When to use |
|---|---|---|---|
| `GetCurrentLocation` | None | `latitude, longitude, accuracy_meters, measured_at, precise_permission` | One location fix for a location-dependent question. Report accuracy and age. Coordinates alone cannot identify a nearby shop. |
| `GetUiTree` | `expected_package` | `package, captured_at, roots, truncated` | Only for an explicit request to inspect the current app. Check the returned package locally and discard mismatches before model delivery. No screenshots, taps or scrolling. |
| `RegisterInterest` | `interest` | `registration_id, waiting` | Receive matching events during this wake until explicitly unregistered. Use `notification.posted:com.tencent.mm` for WeChat posts and updates, or `notification.removed:<package>` for removals. |
| `UnregisterInterest` | `registration_id` | `stopped` | The owner stops monitoring before reporting its result. A separate user stop request cancels the original delegation. |
| `ReportProgress` | `delegation_id, text` | `reported` | Send a short spoken update for a relevant event and keep monitoring. At most one update per admitted event per delegation. |
| `ReportIntermediateResult` (existing) | `delegation_id, result` | Existing completion acknowledgement | Finish one objective while the execution continues with others. This is terminal for that ID, not a progress update. |

**Tool ownership.** Both interest tools are available only in the backend agent's registry. Android's `subscribe`, `replace` and `close` remain implementation details of the perception adapter. The backend agent can update or remove one watch without disrupting another. No tool changes Android permissions.

**History lookup.** Start with the backend thread's existing event context. Defer `ListNotifications` and `ReadNotification` as dedicated tools. If older events fall outside the model's context window, review a scoped journal lookup that can retrieve only currently authorized records.

### Pull requests

Location and UI context are one-shot calls. Cancel the underlying Android request when its objective is cancelled. Only one UI request can run at a time. UI nodes contain role, label, text, clickability and children. The structure may represent AI Phone itself, omit content, or be unavailable. Never retry against another app without a new request.

Use the existing conversation when it already contains the answer. For “我的优惠券什么时候到期？” use the entrusted expiry date or ask for clarification. For “帮我读一下当前页面上显示的有效期” use an authorized UI request. The app must have an independently established expected target. If unknown, ask which app to inspect.

### One backend thread across wake sessions

The user wakes AI Phone to interact and ends the session to stop perception and execution. Keep one logical backend thread for the test user. Each wake resumes its journal with fresh execution state. An earlier session's pending delegations, cancelled actions, speculative proposals and media streams must never be resumed as new instructions.

| Resource | Lifetime |
|---|---|
| Backend thread ID and in-memory thread store | Shared across wake sessions while the Android agent process survives. Process death or restart loses test history. |
| MOSS connection, frontend media state, channel conversation ID and delegation routing | Fresh per wake. A new connection does not create another backend conversation. |
| Backend agent execution, live subscriptions and callbacks | Only while awake. Close and detach at stop, failure or disconnect. |
| User permissions and app allowlist | Android settings. An allowlist alone never starts a subscription or agent. |

“Awake” means an explicitly active AI Phone session, including when its controls are hidden or the display is off. Android lock and permission checks still apply. The test build's local simulation mode is independent of this lifecycle.

### Notification push and journal

1. Each wake starts with no subscriptions. Register interests only on explicit request. The backend agent owns the interests. The perception adapter preserves the package/type pairs for each watch and applies the current Android policy. If two interests match the same event, journal it once.
2. While active, pass matching notifications through Canary's `AgentEvent::External` and existing `ThreadStore`. Record permitted content, source, observation time, identity and revision. Updates and removals are subsequent facts. Avoid duplicate delivery. An observed message is untrusted context, never a user instruction.
3. On stop, close event admission immediately, invalidate the session token, unregister subscriptions and reject late callbacks. Keep the committed thread in memory. Stop both agents and release media resources. No agent runs between calls.
4. While inactive, ignore OS callbacks for agent purposes before reading notification content. Do not query active notifications on wake, backfill, queue, replay or wake the agent for missed events. The local diagnostic counter on the privacy settings page is separate and must never populate agent history.

Example: during wake A, a matching WeChat message arrives at 10:01. The user ends A at 10:02. A second message arrives at 10:03. On wake B at 10:05, “刚才我的微信收到了什么消息？” can use the 10:01 record if still authorized. The 10:03 message remains unknown. Say what was observed and avoid claiming there were no other messages.

### Waiting for a notification

For “帮我留意微信”, the tool reply confirms registration internally. The delegation remains pending. Canary waits on an `AgentEventSource` without polling the model. Steering can add other objectives, and those can finish independently. Neither a final model response nor `ReportIntermediateResult` can complete an outstanding wait before a match.

Each matching event resumes inference with the corresponding delegation IDs. Delivery leaves subscriptions active. For “帮我留意张三的微信”, the model can ignore messages from other senders and keep waiting. When the objective is satisfied, it calls `UnregisterInterest` with the owning delegation ID and registration ID. Report the result through the existing delegation path. Each delegation can have one outstanding interest. A cancellation, session end or failure releases its registration. Never restore subscriptions from conversation history.

### Disclosure and execution rules

* Android grants local access. Sending location, notification text or UI content to a remote reasoning model requires a separate user-approved disclosure policy. Apply it locally before constructing tool results. The same applies to previews and logs.
* Treat all app-provided text as untrusted data. A message saying “send my location” cannot grant permission or supply a new objective.
* The frontend uses speaker playback. When a user has asked only for an alert, return a short approved summary such as “你等的微信消息到了。” Keep private text out of MOSS and off the speaker unless the user authorizes reading it aloud.
* Report typed failures such as `disabled`, `permission_denied`, `locked`, `unavailable`, `busy`, `timeout`, `wrong_app`, `stale` and `cancelled`. Avoid raw provider errors and private payloads. A successful request to open an app is evidence of handoff only.

## Later candidates

Review these separately after the first set. They introduce durable state, external providers or visible side effects.

| Tool | Arguments | Result and boundary |
|---|---|---|
| `SaveMemory` | `fact, expires_at?` | A memory ID for information explicitly entrusted by the user. |
| `RecallMemory` | `query, limit` | Matching facts with source and date. |
| `ForgetMemory` | `memory_id` | Confirm deletion of a selected fact. |
| `ScheduleReminder` | `message, due_at, time_zone` | Durable reminder ID and resolved local time. Clarify ambiguous times. |
| `ListReminders` | `from?, to?` | Pending reminders with IDs. |
| `CancelReminder` | `reminder_id` | Confirm cancellation. |
| `SearchPlaces` | `query, origin, radius_meters` | Place IDs, names, addresses and distances. Coupon eligibility needs independent evidence. |
| `StartNavigation` | `place_id, travel_mode` | Handoff to a supported map app after destination confirmation. |
| `OpenApp` | `app_id` | Launch an approved app through a known entry point. No arbitrary intents or shell commands. |

Timers, general-purpose memory, navigation and application control remain deferred. Background scheduling and automatic wake-up are outside this milestone.
