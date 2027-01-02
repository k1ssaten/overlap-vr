------------------------------ MODULE Link -----------------------------
EXTENDS Naturals
CONSTANT Fixed
VARIABLES issued, found, answers, accepted, latest, replies, aligned
vars == <<issued, found, answers, accepted, latest, replies, aligned>>

\* Replies.kt. Numbers identify publications, not capture time.
\* 0 means no result. A correction can reuse all pictures of the first answer.
Init == /\ issued = 0 /\ found = 0 /\ answers = {} /\ accepted = 0
        /\ latest = 0 /\ replies = {} /\ aligned = 0
Tell == /\ issued < 3 /\ issued' = issued + 1 /\ found' = issued'
        /\ answers' = answers \union {issued'}
        /\ aligned' = IF Fixed THEN 0 ELSE aligned
        /\ UNCHANGED <<accepted, latest, replies>>
\* Sleep, jump or incompatible layout. Old replies can still be in flight.
Clear == /\ found # 0 /\ found' = 0 /\ aligned' = 0
         /\ UNCHANGED <<issued, answers, accepted, latest, replies>>

\* Client.take Aligner.Hear. Retain messages for duplicate
\* delivery. Reordering here is stronger than TCP within one connection.
Hear(i) == /\ i \in answers /\ (~Fixed \/ i > latest)
           /\ accepted' = i /\ latest' = IF latest < i THEN i ELSE latest
           /\ UNCHANGED <<issued, found, answers, replies, aligned>>
\* Aligner.tell abstracts a successful fit and settled move.
Confirm == /\ accepted # 0 /\ replies' = replies \union {accepted}
           /\ UNCHANGED <<issued, found, answers, accepted, latest, aligned>>
\* Replies.kt. An old confirmation may cross a new answer.
Receive(i) == /\ i \in replies /\ found # 0 /\ (~Fixed \/ i = found)
              /\ aligned' = i
              /\ UNCHANGED <<issued, found, answers, accepted, latest, replies>>
Drop(i) == /\ answers' = answers \ {i} /\ replies' = replies \ {i}
           /\ UNCHANGED <<issued, found, accepted, latest, aligned>>

\* Client.serve and Host.kt discard old queues. The next
\* layout can cause another Tell. The two directions do not share a clock.
Reconnect == /\ answers' = {} /\ replies' = {} /\ accepted' = 0
             /\ latest' = 0 /\ aligned' = 0
             /\ UNCHANGED <<issued, found>>
Next == Tell \/ Clear \/ Confirm \/ Reconnect \/ (\E i \in 1..issued :
        Hear(i) \/ Receive(i) \/ Drop(i))
Newest == accepted = latest
Checked == aligned = 0 \/ aligned = found
Safety == Newest /\ Checked
========================================================================
