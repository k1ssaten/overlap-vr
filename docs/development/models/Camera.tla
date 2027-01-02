---------------------------- MODULE Camera -----------------------------
EXTENDS Integers
CONSTANT Fixed
VARIABLES display, flow, age, service, permission, owner, sessions, valid, loaded,
          id, first, left, ready, fault
clock == <<display, flow, age, service, permission>>
job == <<owner, sessions, valid, loaded, id, first, left, ready>>
Jobs == {"guide", "helper"}

\* Wake.kt. Half-second ticks, saturated after the last threshold.
\* -1 is display off. A blind gap or a service stop ends the epoch.
Init == /\ display = -1 /\ flow = 0 /\ age = 3 /\ service = TRUE /\ permission = TRUE
        /\ owner = "" /\ sessions = {} /\ valid = FALSE /\ loaded = FALSE
        /\ id = FALSE /\ first = TRUE /\ left = FALSE /\ ready = FALSE /\ fault = ""
MayContinue == service /\ permission /\ display >= 0 /\ age <= 1
MayOpen == MayContinue /\ display >= 8 /\ flow >= 4
Awake == service /\ display >= 0 /\ valid /\ ~(display > 20 /\ age > 2)
Tick(pose) ==
    /\ display >= 0 /\ display' = IF display < 21 THEN display + 1 ELSE 21
    /\ age' = IF pose THEN 0 ELSE IF age < 3 THEN age + 1 ELSE 3
    /\ flow' = IF pose /\ age > 0 THEN 0 ELSE IF flow < 4 THEN flow + 1 ELSE 4
    /\ UNCHANGED <<service, permission, job, fault>>
Power(d,s) ==
    /\ display' = d /\ service' = s /\ valid' = FALSE
    /\ age' = 3 /\ flow' = 0
    /\ UNCHANGED <<owner, sessions, loaded, id, first, left, ready, fault, permission>>
\* Hub.kt. The permission can change before the next service poll.
Permission == /\ permission' = ~permission
              /\ UNCHANGED <<display, flow, age, service, job, fault>>

\* Hub.kt and Room.kt. Release only after close and join.
Begin(j) == /\ owner = "" /\ MayOpen /\ owner' = j /\ valid' = TRUE
            /\ UNCHANGED <<clock, sessions, loaded, id, first, left, ready, fault>>
End == /\ owner # "" /\ sessions = {} /\ owner' = "" /\ valid' = FALSE
       /\ id' = FALSE /\ loaded' = FALSE /\ left' = FALSE
       /\ UNCHANGED <<clock, sessions, first, ready, fault>>
Leave == /\ owner = "guide" /\ left' = TRUE
         /\ UNCHANGED <<clock, owner, sessions, valid, loaded, id, first, ready, fault>>

\* Eyes.kt. Each watch checks again after its first
\* network wait, even if id is nonzero from the previous session.
Open == /\ owner # "" /\ owner \notin sessions /\ Awake /\ MayOpen
        /\ (~Fixed \/ ~left) /\ sessions' = sessions \union {owner}
        /\ UNCHANGED <<clock, owner, valid, loaded, id, first, left, ready, fault>>
Disconnect == /\ sessions # {} /\ sessions' = sessions \ {owner}
              /\ first' = TRUE /\ ready' = FALSE
              /\ UNCHANGED <<clock, owner, valid, loaded, id, left, fault>>
Network == /\ owner # "" /\ loaded' = ~loaded
           /\ UNCHANGED <<clock, owner, sessions, valid, id, first, left, ready, fault>>
Ready == /\ owner \in sessions /\ Awake /\ ~ready /\ (~id \/ loaded)
         /\ (~first \/ MayOpen) /\ ready' = TRUE
         /\ UNCHANGED <<clock, owner, sessions, valid, loaded, id, first, left, fault>>

\* Ml.kt Exposure.kt. A seed write is not a picture.
\* A refusal leaves first unchanged. A short gap does not reset an open session.
Allowed == Awake /\ (~Fixed \/ (~left /\ IF first THEN MayOpen ELSE MayContinue))
Submit == /\ ready /\ Allowed
          /\ fault' = IF left THEN "afterBack" ELSE IF ~permission THEN "revoked"
                      ELSE IF age > 1 \/ (first /\ (display < 8 \/ flow < 4))
                           THEN IF first THEN "first" ELSE "later"
                           ELSE ""
          /\ ready' = FALSE /\ first' = FALSE /\ id' = TRUE
          /\ UNCHANGED <<clock, owner, sessions, valid, loaded, left>>
Skip == /\ ready /\ ~Allowed /\ ready' = FALSE
        /\ UNCHANGED <<clock, owner, sessions, valid, loaded, id, first, left, fault>>
Resume == ready /\ ~first /\ Awake /\ ~left /\ permission /\ age = 0 => ENABLED Submit
Next == Leave \/ (\E p \in BOOLEAN : Tick(p)) \/ Power(-1, service) \/ Power(0, service)
        \/ Power(-1, ~service) \/ Permission \/ (\E j \in Jobs : Begin(j)) \/ End
        \/ Open \/ Disconnect \/ Network \/ Ready \/ Submit \/ Skip
OneSession == sessions \subseteq {owner}
FreshLater == fault # "later"
FreshFirst == fault # "first"
Stopped == fault # "afterBack"
Granted == fault # "revoked"
Safety == Resume /\ Stopped /\ OneSession /\ FreshLater /\ FreshFirst /\ Granted
========================================================================
