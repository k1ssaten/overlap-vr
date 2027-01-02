package feedback

// AppElevated tells in the words of the log if this app runs as administrator.
func AppElevated() string {
	if Elevated() {
		return "yes"
	}
	return "no"
}
