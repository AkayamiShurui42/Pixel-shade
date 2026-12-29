# Reference-driven runtime repair (December 2026)

Reference: https://github.com/dennisjsk/pixel-shade at c545bc5.
The reference implements a Samsung-specific, accessibility-hosted shade and is GPL-3.0.
This patch independently implements behavioral improvements using the existing Crimson Pixel
Shade architecture; no reference source files or artwork are imported. Samsung-specific
window recognition and device commands are not presumed valid on OxygenOS.

## Changes
- Guard both overlay trigger paths with device interactivity, keyguard, and the existing
  landscape setting. Register real attachment state, catch overlay attachment failures,
  and refresh the fallback when Accessibility loses its trigger.
- Persistent stock-shade suppression now requires an attached trigger, not merely a
  permission or connected service. Reconcile on screen/configuration/binder changes;
  restore when the replacement is unavailable. Restore button clears the stored request.
- Stop collapsing arbitrary SystemUI accessibility-window events. Collapse only during
  an explicit valid pull-down gesture. Keep existing OnePlus/Shizuku backend, geometry,
  per-edge activation and horizontal brightness behavior.
- Close notification activity on screen off; never expose the replacement on keyguard.
- Clear stale notification cards when the listener disconnects; use the existing
  notification PendingIntent, per-card expansion, horizontal dismiss for clearable
  cards, explicit free-form RemoteInput reply, and an actual pager for multiple media cards.
  Clear all is scoped to visible, clearable regular notifications.
- Remove nonfunctional decorative Quick Settings page indicators.

## Verification
Run :app:testDebugUnitTest and :app:assembleDebug using the repository CI, including its
vendored Shizuku Plus client and stable debug signing. A successful build is not a device
test. Test screen lock/unlock, orientation, accessibility disconnect/reconnect, Shizuku
disconnect/reconnect, all configured edges, notifications/replies/media and native
stock-shade recovery on the OnePlus 15 before merging. Do not suppress Android's stock
shade if the replacement is not proven on the actual phone.

## Remaining gaps
The current activity-based renderer cannot follow a finger from a separate trigger
window the way the reference's accessibility-hosted Compose overlay does. A future
migration requires lifecycle/saved-state owners, interaction and insets validation,
OnePlus compatibility and a reliable recovery path. This is not a claim of full parity.
Choice-only/data-only remote inputs are not supported; their actions stay disabled.

## Follow-up: native-style motion and primary interception

Cody clarified that the main failures were stock-shade interception and the clunky animation,
not notification options. The follow-up keeps the existing V2 composable/settings and adds an
accessibility-owned Compose window. A top-edge drag updates revealed screen pixels before
finger-up, and a common continuous state spans closed / notifications / expanded QS. The
header and dismiss handle drag this state continuously; release velocity and distance choose
an anchor with eased settling. Alternate edges can use the overlay, while the Activity
remains a fallback and preview. The status bar's measured touch height is used for the
interception strip. Native pane-event fallback is constrained to recognized shade labels;
no indiscriminate collapse of SystemUI dialogs. Persistent stock blocking requires a working
accessibility strip or a registered side/bottom bypass rather than a top-only app overlay.
If overlay launch fails the suppression request is cleared and Android's shade restored.
No screenshots or source files from the reference are embedded.
Physical OnePlus verification remains essential; test actual stock shade and gesture traces
with suppression off first, including lock/unlock, back navigation and failure recovery.
