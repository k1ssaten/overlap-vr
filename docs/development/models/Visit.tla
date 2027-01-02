----------------------------- MODULE Visit -----------------------------
EXTENDS Naturals
CONSTANT Fixed
VARIABLES serial, attached, left, door, rooms, pending, moves, tries, late, window, built, joined
owner == <<serial, attached, left>>
vars == <<owner, door, rooms, pending, moves, tries, late, window, built, joined>>
D == 0..1
None == 4
Guide == attached # None

\* RoomRequests.kt. UUID equality suffices. 1 and 2 are deliberate
\* starts, 0 is a missing ID, 3 an Intent restored from an earlier process.
Start(n) == /\ serial' = n /\ attached' = None /\ left' = FALSE /\ rooms' = {}
            /\ pending' = [i \in D |-> 1 - i] /\ moves' = 0 /\ tries' = 0
            /\ late' = None /\ window' = FALSE /\ built' = {} /\ joined' = {}
Init == /\ serial = 1 /\ attached = None /\ left = FALSE /\ door = 0 /\ rooms = {}
        /\ pending = [i \in D |-> 1 - i] /\ moves = 0 /\ tries = 0
        /\ late = None /\ window = FALSE /\ built = {} /\ joined = {}
Again == /\ left /\ serial = 1 /\ Start(2) /\ UNCHANGED door

\* App.kt Visit.kt. Both onCreate and onNewIntent pass
\* the number to enter. An old intent may arrive at any point in a new visit.
Enter(d,id) ==
    /\ IF id = serial THEN pending[d] > 0 ELSE id \in {0,3} \/ (id = 1 /\ serial = 2)
    /\ pending' = IF id = serial THEN [pending EXCEPT ![d] = @ - 1] ELSE pending
    /\ IF (IF Fixed THEN left \/ id # serial ELSE ~Guide /\ d = late)
       THEN /\ late' = None /\ UNCHANGED <<attached, door, rooms, tries, built, joined>>
       ELSE /\ attached' = id /\ door' = d /\ tries' = 0 /\ rooms' = rooms \union {d}
            /\ built' = built \ {d} /\ joined' = joined \ {d} /\ late' = late
    /\ UNCHANGED <<serial, moves, left, window>>

\* Visit.kt. One burst per visit, no 20 s reset. Do not merge retries.
Covered == /\ Guide /\ tries = 0 /\ moves < 8
           /\ moves' = moves + 1 /\ tries' = 1
           /\ pending' = [pending EXCEPT ![1-door] = @ + 1]
           /\ rooms' = {door} /\ built' = built \intersect {door}
           /\ joined' = joined \intersect {door}
           /\ UNCHANGED <<owner, door, late, window>>
Retry == /\ Guide /\ tries \in 1..2 /\ tries' = tries + 1
         /\ pending' = [pending EXCEPT ![1-door] = @ + 1]
         /\ UNCHANGED <<owner, door, rooms, moves, late, window, built, joined>>
Seen == /\ Guide /\ tries = 0 /\ rooms' = {door}
        /\ built' = built \intersect {door} /\ joined' = joined \intersect {door}
        /\ UNCHANGED <<owner, door, moves, tries, pending, late, window>>

\* Room.kt. Late builds are ignored. Join.kt add/cut/
\* solve/now affect the current Stand's private track. Clear on world change.
Build(d) == /\ Guide /\ d = door /\ d \notin built /\ built' = built \union {d}
            /\ UNCHANGED <<owner,door,rooms,pending,moves,tries,late,window,joined>>
Join(d) == /\ Guide /\ d = door /\ d \in built /\ joined' = joined \union {d}
           /\ UNCHANGED <<owner,door,rooms,pending,moves,tries,late,window,built>>
World == /\ joined' = {}
         /\ UNCHANGED <<owner,door,rooms,pending,moves,tries,late,window,built>>

\* Visit.kt. Leave invalidates the number before closing either door.
Leave(fallback) ==
    /\ Guide /\ (~fallback \/ tries = 3 \/ (tries = 0 /\ moves = 8))
    /\ late' = IF ~Fixed /\ (tries # 0 \/ fallback) THEN 1 - door ELSE None
    /\ attached' = None /\ left' = TRUE /\ rooms' = {} /\ built' = {} /\ joined' = {}
    /\ tries' = 0 /\ window' = fallback /\ UNCHANGED <<serial, door, moves, pending>>
Timeout == /\ window \/ (~Guide /\ ~left)
           /\ left' = TRUE /\ late' = IF Fixed THEN None ELSE 0
           /\ window' = FALSE /\ UNCHANGED <<serial,attached,door,rooms,pending,moves,tries,built,joined>>
Next == IF left /\ Guide THEN UNCHANGED vars
        ELSE Covered \/ Retry \/ Seen \/ Timeout \/ Again \/ World \/ (\E f \in BOOLEAN : Leave(f))
             \/ (\E d \in D : Build(d) \/ Join(d) \/ (\E id \in 0..3 : Enter(d,id)))

Drawers == IF Fixed THEN built \intersect {door} ELSE built
NoRestart == left => ~Guide
CurrentVisit == Guide => attached = serial
Closed == ~Guide => rooms = {}
OneDraw == Drawers # D
CurrentHead == joined \subseteq built
CanExit == ~Guide \/ ENABLED Leave(FALSE)
Safety == NoRestart /\ CurrentVisit /\ Closed /\ OneDraw /\ CurrentHead /\ CanExit
========================================================================
