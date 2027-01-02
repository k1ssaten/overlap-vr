---------------------------- MODULE Recovery ---------------------------
EXTENDS Naturals
\* One verified local change, optionally preceded by the silent SteamVR
\* correction for the same jump. Units are translations along a single axis.
VARIABLES actual, fit, world, silent, next, applied
vars == <<actual, fit, world, silent, next, applied>>
Init == /\ actual = 0 /\ fit = 0 /\ world = 0 /\ silent = FALSE
        /\ next = 0 /\ applied = 0

\* silent.go. Admit another change after the last local recovery.
Jump == /\ actual = fit /\ actual < 2 /\ actual' = actual + 1
        /\ silent' = TRUE /\ UNCHANGED <<fit, world, next, applied>>
\* align.go. Only a silent jump can provisionally change world.
Follow == /\ silent /\ silent' = FALSE
          /\ world' = IF next = 0 THEN world + 1 ELSE world
          /\ UNCHANGED <<actual, fit, next, applied>>
\* recovery.go. A repeated batch keeps the same pending comparison.
FrameOf == /\ actual # fit /\ next' = actual
           /\ UNCHANGED <<actual, fit, world, silent, applied>>
\* recovery.go. The frame check succeeded. Use the stored fit as the
\* base even if follow already moved world. Discard any pending silent jump.
Recover == /\ next # 0 /\ world' = fit + (next - fit) /\ fit' = next
           /\ next' = 0 /\ silent' = FALSE /\ UNCHANGED <<actual, applied>>
\* align.go. Ignore smoothing and look at the absolute goal.
Move == /\ applied' = world /\ UNCHANGED <<actual, fit, world, silent, next>>
Next == Jump \/ Follow \/ FrameOf \/ Recover \/ Move
Safety == /\ applied <= world /\ fit <= world /\ world <= actual
          /\ (next = 0 /\ ~silent => world = actual)
========================================================================
