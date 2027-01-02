---------------------------- MODULE Command ----------------------------
EXTENDS Integers
CONSTANT Fixed
W == {1,2}
VARIABLES session, seq, q, p, pc, start, odd, readSeq, readQ, used
vars == <<session, seq, q, p, pc, start, odd, readSeq, readQ, used>>
memory == <<session, seq, q, p>>
writers == <<pc, start, odd>>
reader == <<readSeq, readQ, used>>
Empty == [w \in W |-> 0]

\* shared.go. Two one-shot writers. Their numbers mark both
\* halves of each move. Value 0 is an unpublished initial command.
Init == /\ session = 1 /\ seq = 0 /\ q = 0 /\ p = 0
        /\ pc = Empty /\ start = Empty /\ odd = Empty
        /\ readSeq = -1 /\ readQ = 0 /\ used = <<0,0>>
Start(w) ==
    /\ pc[w] = 0 /\ (~Fixed \/ (\A i \in W : pc[i] \in {0,6}))
    /\ pc' = [pc EXCEPT ![w] = 1]
    /\ start' = [start EXCEPT ![w] = session]
    /\ odd' = [odd EXCEPT ![w] = IF seq % 2 = 0 THEN seq + 1 ELSE seq]
    /\ UNCHANGED <<memory, reader>>
Write(w) ==
    /\ pc[w] \in 1..5
    /\ pc' = [pc EXCEPT ![w] = @ + 1]
    /\ CASE pc[w] = 1 -> /\ seq' = odd[w] /\ UNCHANGED <<q,p>>
         [] pc[w] = 2 -> /\ ~Fixed \/ session = start[w]
                         /\ UNCHANGED <<seq,q,p>>
         [] pc[w] = 3 -> /\ q' = w /\ UNCHANGED <<seq,p>>
         [] pc[w] = 4 -> /\ p' = w /\ UNCHANGED <<seq,q>>
         [] pc[w] = 5 -> /\ seq' = IF seq = odd[w] THEN seq + 1 ELSE seq
                         /\ UNCHANGED <<q,p>>
    /\ UNCHANGED <<session, start, odd, reader>>
Die(w) == /\ pc[w] \in 1..5 /\ pc' = [pc EXCEPT ![w] = 6]
          /\ UNCHANGED <<memory, start, odd, reader>>

\* memory.cpp. Begin invalidates the session before clearing seq.
\* No driver read spans Begin (Cleanup removes the tap and drains callbacks).
Begin == /\ session = 1 /\ session' = 2 /\ seq' = 0 /\ q' = 0 /\ p' = 0
         /\ readSeq' = -1 /\ readQ' = 0 /\ used' = <<0,0>>
         /\ UNCHANGED writers

\* memory.cpp. An unsuccessful read keeps only a prior success.
Sample == /\ readSeq = -1 /\ seq % 2 = 0 /\ (~Fixed \/ seq # 0)
          /\ readSeq' = seq /\ readQ' = q
          /\ UNCHANGED <<memory, writers, used>>
Finish == /\ readSeq # -1 /\ readSeq' = -1
          /\ used' = IF readSeq = seq /\ p # 0 THEN <<readQ,p>> ELSE used
          /\ UNCHANGED <<memory, writers, readQ>>
Next == (\E w \in W : Start(w) \/ Write(w) \/ Die(w)) \/ Begin \/ Sample \/ Finish
        \/ UNCHANGED vars

Whole == used[1] = used[2]
Current == used[2] = 0 \/ start[used[2]] = session
TwoWriters == session = 1 => Whole
Safety == Whole /\ Current
========================================================================
