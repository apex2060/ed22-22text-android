# 22 Text reporting contract (draft for Little Explorer). Ryan t649u: "adapted and integrated in similar fashion to the '22 Web'. In reporting - coordinate reporting with Little Explorer"

Status: **draft, revision 3.**

- Revision 2 applied Little Explorer's review (`/workspace/ed22/text22/spec-review.md`, items 1-7).
- Revision 3 applies Ryan's answers on the 22 Text card (t650s3055):
  - full message text goes to Ed22;
  - contact names are sent;
  - the kiosk makes 22 Text the default SMS app and disables the stock SMS app;
  - publishing is set up.
- The app lives in the private repo `apex2060/ed22-22text-android`; the kiosk side is ed22-kiosk PR #29 (draft). Both implement exactly this.
- The release key exists (alias `ed22text`, cert SHA-256 `1f2cdf9bd14d4e3a0c72521f13d9b4d2d64e7e09aced682987f43b1381474cda`), and that cert is pinned in PR #29.
- **Nothing is live yet.** The remaining step is Ryan's "ship": merge PR #29 (new kiosk build) and merge the 22 Text PR to main (first 22 Text release).

App: **22 Text**, package `org.ed22.text22`, an SMS/MMS app (the default SMS app on the phone). It has no login. The Little Explorer kiosk supplies the active `studentId` (never childId) and writes the data as its signed-in account.

## 1. The doc

`students/{studentId}/team/portfolio/activity/22text:{YYYY-MM-DD}`

- ONE doc per child per local day (the phone's zone, the same as 22 Web).
- One entry per 22 Text install under `installs.{installId}`. `installId` = `22text-<20 hex>`, random per on-device log chain.
- Only the kiosk writes it in v1 (generic bridge `content://org.ed22.kiosk.apps`, `putDay`). No server endpoint writes this doc. The web side never re-rolls.

### Written in ONE Firestore transaction (read the whole doc, then set with merge)

If the doc is new, these base fields:

```
{v:1, studentId, kind:'progress', source:{addon:'22text', ref:{date, toolId:'app:org.ed22.text22'}},
 planId:null, title:'22 Text', subject:null, tags:[], at, by:<kiosk uid>, byRole:'system', href:null, date}
```

On EVERY write, also:

- `dedupeKey: 'tool:app:org.ed22.text22:{date}'`
- `source: {addon:'22text', ref:{date, toolId:'app:org.ed22.text22'}}`
- `installs.{installId}`: the entry below (after the doc cap in section 2), plus `updatedAt` (server time)
- `summary` + `metrics`, rebuilt from the WHOLE doc (every install) with the rule in section 3
- `at` (the later of the stored value and the newest message), `updatedOn` (server time)

### `installs.{installId}` (built by 22 Text)

```js
{
  platform: 'android', appVersion: '1.0.N',
  metrics: { messages, received, sent, sms, mms, failed, blocked, hidden, reported, flagged, emergency },   // numbers, full-day counts
  top: [ {label, n} ],             // roll input only: label = contact name, else the number (ALWAYS a non-empty string); n ALWAYS a number. Max 50.
  contacts: [ {address, name|null, received, sent} ],   // max 50, most messages first. Names from the child's phone contacts (Ryan: names are sent). The only place names appear besides top labels.
  messages: [                      // newest first, max 500, cut oldest-first to the byte caps (section 2)
    { at: ISO, logSeq, direction: 'in'|'out', transport: 'sms'|'mms',
      from: '+1555…'|null, to: ['+1555…'],
      body: '…' (FULL text; only a single body over 100,000 UTF-8 bytes is cut), bodyTruncated: bool,
      status: 'received'|'queued'|'sent'|'delivered'|'failed'|'send_blocked',
      emergency: bool, codesRedacted: bool,
      attachments: [ {contentType, sizeBytes, dHash, explicit, suggestive, action} ] }   // ONLY flagged attachments
  ],
  messagesTruncated: bool
}
```

- `status` is the latest known status (later `message_status` events are folded in by provider URI).
- `attachments[]` lists only flagged pictures and videos (`action` set). Unflagged ones are only counted in `metrics.mms`.
  - Values of `action`:
    - `hidden`: received, explicit, hidden on the phone
    - `send_blocked`: the child was stopped from sending it
    - `reported`: questionable, shown but flagged
  - `explicit` = porn + hentai and `suggestive` = sexy (0-1, 3 decimals), the same pair 22 Web shows.
  - No SHA-256 and no raw five-way scores.
- **No pixels or files ever.**
  - The bridge refuses (`denied`, reason `pixels`) any wire containing `data:<type>/`, `blob:` or `;base64,`, for every bridge app. These are the same strings cloud/filterCheck refuses.
  - So 22 Text neutralises those strings in user text (body, contact names) before sending: `data:image/` becomes `data :image/`, `blob:` becomes `blob :`, `;base64,` becomes `; base64,`. Otherwise one text could lose a whole day.
- Sign-in codes are replaced with `[code]` before logging (`codesRedacted: true`).
- `metrics.flagged` = `hidden` + `reported`. `hidden` counts both `hidden` and `send_blocked` attachments. `blocked` = messages whose status is `send_blocked`.
- No per-message names map. A view gets names from `contacts[]`, merged across installs by address.
- Field names avoid `seconds` (Fire.clean).

## 2. Sizes (UTF-8 bytes) and cadence

| Where | Cap | Over the cap |
|---|---|---|
| App: one install's entry | **600,000 bytes** | 22 Text drops its oldest messages and sets `messagesTruncated` |
| Kiosk: one putDay wire | **700,000 bytes** | `denied` `too_large`, never retried |
| Kiosk: the whole merged doc, checked inside the transaction | **800,000 bytes** (the same as filterCheck's `maxBytes`) | The kiosk drops **this install's oldest** messages until the doc fits and sets `messagesTruncated: true`. `metrics` stay the app's full counts, so totals and summary stay true. If it can't fit even with no messages (other installs fill the doc): `denied` `too_large` |

- Message text is sent in full (Ryan). The only per-body limit is 100,000 UTF-8 bytes against a pathological message (`bodyTruncated: true`; real SMS/MMS text never gets near it). The list is capped at 500 messages. The byte caps above still apply, and the no-pixels rule still applies to the text.
- A typical day (about 150 messages at about 300 bytes each, roughly 45 KB) never reaches the caps.
- An oversized write is never an endless retry. Every size failure is `denied`, which 22 Text never retries. A Firestore `INVALID_ARGUMENT` (doc too big) is also mapped to `denied`. The same unchanged day is retried at most 20 times on `error`.

**Cadence:**

- One putDay at most every **15 minutes** (a WorkManager periodic job), resending the whole day's entry.
- Plus **right away** for a flagged picture (hidden, blocked or reported) or an emergency text.
- Plus right away when the kiosk reports a different child.

## 3. Summary / metrics rule (kiosk `AppBridgePlan.roll`; any future server writer must match it)

```js
roll = e=>{
  let I = Object.values(e.installs || {}).filter(v=>v && typeof v == 'object'), sums = {}, top = {};
  I.forEach(i=>{
    Object.entries(i.metrics || {}).forEach(([k, v])=>{ if(typeof v == 'number') sums[k] = (sums[k] || 0) + v; });
    Array.from(i.top || []).forEach(x=>{
      let l = x && typeof x.label == 'string' ? x.label.trim() : '';
      if(l && typeof x.n == 'number') top[l] = (top[l] || 0) + x.n;
    });
  });
  let t = Object.entries(top).sort((a, b)=>b[1] - a[1] || (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : 0)).slice(0, 3).map(x=>x[0]);
  let seg = (k, one, many)=>sums[k] ? `${sums[k]} ${sums[k] == 1 ? one : many}` : null;
  return {summary: [seg('received', 'received', 'received'), seg('sent', 'sent', 'sent'), t.length && `Top: ${t.join(', ')}`,
      seg('flagged', 'picture flagged', 'pictures flagged')].filter(Boolean).join(' · ') || null,
    metrics: Object.assign({}, sums, {count: sums.messages || 0})};
}
```

- Example: `12 received · 8 sent · Top: Mom, Sam, +15551234567 · 1 picture flagged`. With nothing at all, `summary: null`.
- `metrics` = every numeric key of `installs.*.metrics` summed, plus `count` = `messages`.
- Contract: `top[].label` is always a non-empty string and `top[].n` is always a number. Anything else is skipped by both implementations.
- Top-label ties sort by plain code-unit order (not `localeCompare`).
- **Golden vectors** (input doc → `{summary, metrics}`) live in ed22-kiosk `app/src/test/resources/app-bridge-roll-vectors.json` (run by `AppBridgePlanTest.rollMatchesSharedGoldenVectors`).
  - The same file is copied to `/workspace/ed22/text22/tests/roll-vectors.json`.
  - `node /workspace/ed22/text22/tests/roll.test.js` runs THIS section's JS block, read from this file, against the vectors.
  - Any change to the segments must update the spec, the kiosk and both vector copies together.

## 4. Ed22 side (Little Explorer)

- **No child.js change.**
  - `activity.merge` keeps the stored doc (it comes first) and drops the derived App-tool row with the same `dedupeKey` (`tool:app:org.ed22.text22:{date}`).
  - `openActivity` resolves `source.ref.toolId` to the child's 22 Text App card, then `item.id` (`text22`, from `content/apps` `itemId`), then `text22.js openActivity`.
  - This needs the child to have a 22 Text App card, which is the normal per-child app grant.
  - The Activity line shows messages, not minutes, the same way 22 Web replaced its minutes row.
- **Parent day view:** a sibling feature, `text22.js` + `text22.dialog`, read-only in v1.
  - Totals strip from `metrics`.
  - Contacts first, from `installs.*.contacts`, merged by address.
  - A conversation's text only after tapping a contact.
  - Flagged-picture chips with explicit/suggestive percentages, never images.
  - Emergency texts marked; `messagesTruncated` shown as "older messages that day weren't kept".
- **Firestore rules: no change.** `22text:*` docs are **readable by the student's team, same as all activity** (the team wildcard on `students/{sid}/team/**`). That also means writable.
  - A parents-only restriction can't be added per doc prefix, because rules are OR'd. It would need a general change to the team wildcard for activity, which is raised with Ryan, not done in v1.
  - Note: `summary` ("Top: Mom, Sam") is visible on the Activity list to every team member.
- **Lost day when the device's parent isn't on that child's team.**
  - The kiosk writes as the parent who set up the device (an explorerAuth token for that parent's uid). If that uid isn't in `students/{sid}.team`, the write fails with `permission_denied`.
  - The kiosk answers `denied` and 22 Text never retries, so **that child's day is not reported and is lost from Ed22.** It stays in the phone's local log for 183 days.
- **Default SMS app (kiosk, PR #29):** when 22 Text is installed AND verified (package `org.ed22.text22` signed with the pinned cert above), the kiosk (device owner) makes it the default SMS app. Only after Android confirms 22 Text holds the role does it hide (disable) the stock SMS apps: Google Messages, Samsung Messages, AOSP Messaging/MMS and other known stock apps, plus whatever app held the role before. If 22 Text is missing, unverified or the role change fails, nothing is hidden and anything the kiosk hid earlier is shown again, so the phone can always text. Reported as `status.sms`.
- **Optional, not built:** a `cloud/textFlag`-style alert endpoint for parent pushes on hidden or blocked pictures (metadata only, kiosk JWT + `X-Ed22-Device`, its own `flags.*`, the same roll and vectors). It isn't needed for v1.

## 5. Decisions and open questions

Decided by Ryan (t650s3055):

- Full message text goes to Ed22.
- Contact names are sent (not numbers only).
- The kiosk makes 22 Text the default SMS app and disables the stock SMS app(s).
- Publishing is set up (private repo, release key, CI).

Still open:

1. **Parents-only reading** would need a general rules change (section 4). Today every team member can read activity, including texts.
2. **Retention:** should `22text:*` docs expire? There's no auto-delete for activity docs today.
