------------------------------ MODULE Pose -----------------------------
EXTENDS Naturals
\* Poll reads slots independently. Pick a head slot or a device slot.
\* Represent the two ends of the copy by x and y, labelled by the writer.
VARIABLES head, n, x, y, busy, todo, phase, first, left, right, same, used
vars == <<head, n, x, y, busy, todo, phase, first, left, right, same, used>>
writer == <<n, x, y, busy, todo>>
reader == <<phase, first, left, right, used>>
N == 4

Init == /\ head \in BOOLEAN /\ n = IF head THEN 1 ELSE 2
        /\ x = 0 /\ y = 0 /\ busy = 0 /\ todo = {1,2}
        /\ phase = 0 /\ first = 0 /\ left = 0 /\ right = 0
        /\ same = TRUE /\ used = FALSE

\* memory.cpp. A head is published after copying. Device writes
\* increment seq on both sides. A stopped writer may remain busy forever.
OtherSlot == /\ head /\ n < N /\ busy = 0 /\ n' = n + 1
             /\ UNCHANGED <<x, y, busy, todo, reader, head, same>>
Start(i) == /\ busy = 0 /\ i \in todo /\ (~head \/ n = N)
            /\ busy' = i /\ todo' = todo \ {i}
            /\ n' = IF head THEN n ELSE n + 1
            /\ UNCHANGED <<x, y, reader, head, same>>
Copy == /\ busy # 0
        /\ CASE x # busy -> /\ x' = busy /\ UNCHANGED <<y, n, busy>>
             [] y # busy -> /\ y' = busy /\ UNCHANGED <<x, n, busy>>
             [] OTHER -> /\ n' = n + 1 /\ busy' = 0 /\ UNCHANGED <<x, y>>
        /\ UNCHANGED <<todo, reader, head, same>>

\* shared.go. Choose read index zero by translation. A reader
\* that starts too late skips it. Failed attempts never return their copy.
Poll == /\ phase = 0 /\ (IF head THEN n <= N \div 2 ELSE n % 2 = 0)
        /\ phase' = 1 /\ first' = n
        /\ UNCHANGED <<writer, head, same, left, right, used>>
ReadX == /\ phase = 1 /\ phase' = 2 /\ left' = x
         /\ UNCHANGED <<writer, head, same, first, right, used>>
ReadY == /\ phase = 2 /\ phase' = 3 /\ right' = y
         /\ UNCHANGED <<writer, head, same, first, left, used>>
Return == /\ phase = 3 /\ phase' = 4
          /\ used' = (same /\ IF head THEN n < N - 1 ELSE first = n)
          /\ UNCHANGED <<writer, head, same, first, left, right>>

\* Session is checked again after all copies. A reset can split any read.
Restart == /\ same /\ phase < 4 /\ same' = FALSE
           /\ x' = 3 /\ y' = 3 /\ n' = 2 /\ todo' = {} /\ busy' = 0
           /\ UNCHANGED <<reader, head>>
Next == OtherSlot \/ (\E i \in todo : Start(i)) \/ Copy \/ Poll \/ ReadX \/ ReadY
        \/ Return \/ Restart \/ UNCHANGED vars
Safety == used => same /\ left = right /\ (~head \/ left = 0)
========================================================================
