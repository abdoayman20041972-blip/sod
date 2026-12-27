# Coordinator and fixed room roles

Owner design (2026-12-26/27): a room is run by fixed, ready-made roles —
a coordinator/planner who distributes the work, one executor, a code
reviewer and a UI reviewer — not by a fixed handoff limit. There is no
built-in cap on how many times work may pass between members or how many
turns one owner message may start. Long work is legitimate; only a stuck
loop is a failure, and that is caught by loop protection, not by a counter
that also cuts healthy chains short.

This document is the design. It does not by itself claim any of it is
implemented or device-verified; implementation and a real-device trial are
separate steps (see "Needs the owner / a device" below).

## No fixed handoff or turn limit

- `maxHops` (handoffs between members) and `maxTurnsPerUserMessage`
  (member turns started by one owner message) both use **0 = unlimited**.
  0/0 is the default for a new room.
- A positive value is an explicit cap the owner set for that room. It is
  never a hidden default: the app must not silently re-impose 3/6 (or any
  other number) on a room whose owner did not choose it.
- Validation accepts 0 for both limits; negative values are invalid. (The
  turn limit previously required a positive value; that rule goes away.)
- When a positive cap is reached, the chain stops and the room says so
  plainly, naming the limit that was hit. Reaching an owner-set cap is a
  normal stop, not an error, and completed turns stay in the transcript.

### Migration of stored rooms

Rooms stored before this design carry `maxHops = 3` /
`maxTurnsPerUserMessage = 6` because those were hardcoded defaults, not
choices: no settings UI ever existed for them, so no owner ever picked
3/6. On upgrade, a stored room with exactly 3/6 is migrated to 0/0
(unlimited), once and idempotently. A room carrying any other values is
left untouched — those values could only have come from somewhere
deliberate. Migrating 3/6 therefore never overrides an owner's decision;
it removes a decision the owner never made.

## Fixed ready roles

The core of a room is four fixed roles, offered ready-made when a member
is set up:

- **Coordinator / planner** (`sod_room_role_coordinator`,
  `sod_room_role_planner`): reads the owner's request, splits it into
  work, assigns each piece to a member, examines every reply that comes
  back, alerts and directs the next member, and decides when the work is
  done. The coordinator is a normal member with an assigned role, not a
  hidden system process.
- **Executor** (`sod_room_role_implementer`): exactly one in the fixed
  template. The executor is the single writer in the workspace; work is
  sequential, never two members writing at once.
- **Code reviewer** (`sod_room_role_code_reviewer`): reviews the
  executor's code — correctness, regressions, missing tests — and sends
  findings back through the coordinator.
- **UI reviewer** (`sod_room_role_ui_reviewer`): reviews the interface —
  layout, wording, states, the two-screen setup flow — separately from
  the code review, so neither review crowds out the other.

The remaining ready roles stay available alongside the core four:
architect, reviewer (general), auditor, tester, debugger, security,
internet researcher, writer, translator, UI designer, DevOps and data
analyst (`sod_room_role_architect` … `sod_room_role_data`).

Roles are assigned by the owner, a member may hold more than one role,
and the ready list is a starting point, not a restriction: a free-text
custom role is always allowed. The member's name is the call/@ name; the
role never replaces it.

## Coordinator routing

- Routing stays deterministic and mention-based: a reply that names the
  next member with @mention hands the work to that member; a reply with
  **no mention ends the chain**. Ending without a mention is the normal
  "done / waiting for the owner" outcome, not an error and not a limit
  being hit.
- With a coordinator in the room, replies come back to the coordinator,
  who examines each one before directing the next step: executor →
  coordinator → code reviewer and/or UI reviewer → coordinator → executor
  for a fix round → … until the coordinator's reply names no next member
  and reports the result to the owner.
- The owner may still address any member directly with @mention; the
  coordinator directs the chain, it does not lock the owner out of it.
- A room without a coordinator still works as a plain @mention chain
  under the same rules (mention = hand off, no mention = end). The
  coordinator is the fixed template, not a hard requirement enforced on
  every room.

## Loop protection without a fixed cap

Removing the counter does not mean a room can spin forever unnoticed.
Protection targets stuck loops, not long legitimate work:

- **Repeated-reply detection:** if the chain starts repeating itself —
  the same member returning the same reply, or members passing the same
  work back and forth with no progress — the room stops the chain and
  surfaces it to the owner instead of continuing silently.
- **Stop button:** the owner can stop the room at any moment, mid-chain
  included. Stopping keeps every completed turn in the transcript.
- **Timeouts:** a member turn that does not answer within its timeout
  ends as a visible failure / "needs you" state, never as an endless
  silent wait. Approval requests keep their existing no-reply timeout.
- **Honest failure states:** quota exhaustion, rate limits and sign-in
  failures stop or pause the chain with the real reason shown; they are
  never retried in a tight loop behind the owner's back.
- An owner who wants a hard ceiling for a particular room can still set
  positive handoff/turn limits (next section). The ceiling is then the
  owner's choice for that room, shown in its settings.

## Settings UI

Room settings gain a **Coordinator settings** section
(`sod_room_coordinator_settings`) with two numeric fields, persisted per
room:

- **Handoff limit** (`sod_room_handoff_limit`) — `maxHops`.
- **Turn limit per message** (`sod_room_turn_limit`) —
  `maxTurnsPerUserMessage`.

Both fields default to 0, and 0 is presented as **Unlimited**
(`sod_room_limit_unlimited`) with the hint (`sod_room_limit_hint`):
"0 means unlimited: work continues until a reply names no next member,
or you stop the room." Negative input is rejected. The two-screen member
setup (room/tool/account-model, then role/call name/settings) is
unchanged; these limits live in the room's own settings, not in member
setup, and simplifying the UI must not delete them once added.

All seven strings (`sod_room_role_code_reviewer`,
`sod_room_role_ui_reviewer`, `sod_room_coordinator_settings`,
`sod_room_handoff_limit`, `sod_room_turn_limit`,
`sod_room_limit_unlimited`, `sod_room_limit_hint`) exist in every locale
that carries `sod_room_role_*` (11 `values*` folders), translated, with
apostrophes escaped for Android string resources.

## Needs the owner / a device

Decisions still the owner's:

- What exactly counts as a repeated reply (exact duplicate only, or the
  same member cycling a set number of times) and whether detection stops
  the chain outright or first asks the coordinator to break the loop.
- Per-turn timeout durations, and whether they differ by member type
  (official tool, web member, bridge).
- Whether a new room should be pre-filled with the four core roles as a
  template, or only offer them in the role list.
- Whether reviewer roles are enforced read-only in the workspace, or
  read-only by instruction only.
- Wording of the stop message when an owner-set positive cap is reached.

Needs a real device (nothing here is device-verified yet):

- A real room with dedicated accounts running a chain longer than the old
  3 handoffs / 6 turns, coordinator directing executor → code reviewer →
  UI reviewer → fix round, ending on a reply with no mention.
- The stop button pressed mid-chain, and a deliberately repeating member
  to see loop protection fire.
- An existing stored room at 3/6 upgrading to 0/0 with its transcript and
  members intact.
- The coordinator settings section on device, Arabic/RTL included:
  0 shown as unlimited, a positive cap saved and honoured, negative
  input rejected.
