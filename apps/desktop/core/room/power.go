package room

// PowerRoom contains only stations placed by SteamVR, keyed by serial.
type PowerRoom map[string]PowerStation

type PowerStation struct {
	Generation int `json:"generation"`
	Number     int `json:"number,omitempty"`
	Channel    int `json:"channel,omitempty"`
}

// NumberStations gives the headset's numbers priority, then fills gaps in list order.
func NumberStations(ids []string, numbers map[string]int) {
	taken := map[int]bool{}
	for _, id := range ids {
		n := numbers[id]
		if n > 0 && !taken[n] {
			taken[n] = true
		} else {
			delete(numbers, id)
		}
	}
	next := 1
	for _, id := range ids {
		if numbers[id] != 0 {
			continue
		}
		for taken[next] {
			next++
		}
		numbers[id] = next
		next++
	}
}
