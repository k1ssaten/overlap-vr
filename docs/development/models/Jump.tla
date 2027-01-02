------------------------------ MODULE Jump -----------------------------
EXTENDS Integers
CONSTANT Fixed
VARIABLES epoch, look, crossed, checked, beforeGap, say, stale
vars == <<epoch, look, crossed, checked, beforeGap, say, stale>>

\* Hub.kt. Start with a confirmed measurement. A known
\* rigid change transfers it. If Leap cannot resolve the change, only a
\* new observation can verify it. DriftTracker.kt. hurry and leap advance epoch.
Init == /\ epoch = 0 /\ look = -1 /\ checked = TRUE /\ beforeGap = FALSE
        /\ say = TRUE /\ stale = FALSE /\ crossed = FALSE
Change(kind) ==
    /\ epoch < 3 /\ epoch' = epoch + 1
    /\ checked' = (checked /\ kind = "known")
    /\ beforeGap' = (beforeGap \/ kind = "gap" \/ (Fixed /\ kind = "unknown"))
    /\ say' = (say /\ ~(Fixed /\ beforeGap'))
    /\ crossed' = (look # -1) /\ UNCHANGED <<look, stale>>

\* Hub.kt. No other look starts while a helper holds measuring.
Glance == /\ look = -1 /\ look' = epoch /\ crossed' = FALSE
          /\ UNCHANGED <<epoch, checked, beforeGap, say, stale>>
Finish(good) ==
    /\ look # -1 /\ look' = -1 /\ crossed' = FALSE
    /\ IF look = epoch /\ good
       THEN /\ checked' = TRUE /\ beforeGap' = FALSE /\ stale' = crossed
       ELSE UNCHANGED <<checked, beforeGap, stale>>
    /\ UNCHANGED <<epoch, say>>

\* A PC state may have left the PC before the headset noticed the gap.
Reply == /\ ~Fixed \/ ~beforeGap
         /\ say' = TRUE /\ UNCHANGED <<epoch, look, crossed, checked, beforeGap, stale>>
Next == (\E kind \in {"known","gap","unknown"} : Change(kind))
        \/ Glance \/ (\E good \in BOOLEAN : Finish(good)) \/ Reply
NoOldLook == ~stale
Recheck == ~checked => beforeGap
Confirmed == say => checked
Safety == NoOldLook /\ Recheck /\ Confirmed
========================================================================
