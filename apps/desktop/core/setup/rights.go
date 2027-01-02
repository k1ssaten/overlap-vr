package setup

// Elevation tells if the server of SteamVR runs as administrator.
type Elevation string

const (
	Elevated    Elevation = "yes"
	NotElevated Elevation = "no"
	Unreadable  Elevation = "unreadable" // Windows does not let this app look
	NoElevation Elevation = "unknown"    // there is not one server to ask
)

// Refusal tells why OpenVR in this process must leave the running SteamVR alone. Empty: it may join.
type Refusal string

const (
	AccessDenied   Refusal = "access_denied"
	NoServer       Refusal = "no_server"
	SeveralServers Refusal = "several_servers"
	UnknownServers Refusal = "unknown_servers" // the list of processes is not complete
)
