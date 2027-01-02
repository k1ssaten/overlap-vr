----------------------------- MODULE Align -----------------------------
EXTENDS Naturals
CONSTANT Fixed
VARIABLES driver, move, linked, layout, answer, good, recheck, say
vars == <<driver, move, linked, layout, answer, good, recheck, say>>

\* engine.go. One Step loop, one ordered receiver. A UI snapshot
\* can see the state after any Hear, before the following Step.
Init == /\ driver = 1 /\ move = 0 /\ linked = TRUE /\ layout = 1 /\ answer = 0
        /\ good = FALSE /\ recheck = FALSE /\ say = FALSE

\* align.go. A new answer must reach move before the UI
\* can confirm it. A new room invalidates the head fit and the answer.
Events == {"disconnect","connect","room","withdraw","answer","gap","checked"}
Hear(event) ==
    /\ (event = "connect") = ~linked
    /\ linked' = (event # "disconnect")
    /\ answer' = CASE event = "answer" -> layout
                    [] event \in {"room","withdraw","connect"} -> 0
                    [] OTHER -> answer
    /\ good' = (good /\ event \notin {"room","connect"})
    /\ recheck' = CASE event = "gap" -> TRUE
                     [] event \in {"room","checked"} -> FALSE
                     [] OTHER -> recheck
    /\ say' = (say /\ (~Fixed \/ event = "checked"))
    /\ UNCHANGED <<driver, move, layout>>

\* align.go. Poll fails before reopening a new session.
\* The head fit is lost. The same stations can still fit the old answer.
Restart == /\ driver = 1 /\ driver' = 2 /\ move' = 0
           /\ good' = FALSE /\ say' = FALSE
           /\ UNCHANGED <<linked, layout, answer, recheck>>
\* Layout numbers stand for incompatible sets of stations.
Layout == /\ layout' = 3 - layout /\ say' = FALSE
          /\ UNCHANGED <<driver, move, linked, answer, good, recheck>>
\* Step. A gap permits a provisional move. A successful match
\* describes this SteamVR session, regardless of an earlier move.
Step(fit) ==
    /\ good' = (good \/ (linked /\ fit))
    /\ move' = IF good' /\ layout = answer THEN driver ELSE move
    /\ say' = (good' /\ layout = answer /\ linked /\ ~recheck)
    /\ UNCHANGED <<driver, linked, layout, answer, recheck>>
Next == Restart \/ Layout \/ (\E b \in BOOLEAN : Step(b)) \/ (\E e \in Events : Hear(e))
Present == move = 0 \/ move = driver
Checked == say => linked /\ good /\ layout = answer /\ ~recheck /\ move = driver
Safety == Present /\ Checked
========================================================================
