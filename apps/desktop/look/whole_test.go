package look

import (
	"strings"
	"testing"

	s "github.com/egoist/mygo/style"

	"github.com/k1ssaten/overlap-vr/apps/desktop/core/words"
)

// A line ends between two words, and the text itself stays as it is.
func TestWhole(t *testing.T) {
	for _, x := range []struct {
		l       words.Lang
		in, out string
	}{
		{words.Chinese, "请看向基站", "请+看+向基+站"},
		{words.Chinese, "仍与 OpenHouse 不一致", "仍+与 OpenHouse 不+一+致"},
		{words.Chinese, "如果已退出串流，请重新串流", "如+果已+退+出串+流+，请+重+新串+流"},
		{words.Chinese, "选择“允许后台运行”。约 12 厘米", "选+择“+允+许+后+台+运+行+”+。约 12 +厘+米"},
		{words.Hant, "請重新啟動頭戴式裝置的應用程式", "請+重+新啟+動頭+戴+式+裝+置+的應+用+程+式"},
		{words.Hant, "選擇「允許」。約 12 公分", "選+擇「+允+許+」+。約 12 +公+分"},
		{words.Japanese, "別のステーションを見る", "別+のス+テ+ー+シ+ョ+ン+を見+る"},
		{words.Japanese, "OpenHouse が確定中です。取り外し、再測定", "OpenHouse +が確+定+中+で+す+。取+り+外+し+、再+測+定"},
		{words.Japanese, "同期後、「再開」を 2 台", "同+期+後+、「再+開+」+を 2 +台"},
		{words.English, "Look at a base station", "Look at a base station"},
		{words.Korean, "베이스 스테이션", "베이스 스테이션"},
	} {
		got := whole(x.l, x.in)
		if got != strings.ReplaceAll(x.out, "+", "\u2060") || unjoined(got) != x.in {
			t.Errorf("%q", got)
		}
	}
}

// The lines are not made even where that would cut a word.
func TestWidest(t *testing.T) {
	x := whole(words.Japanese, "ベースステーションの区別に必要です。")
	if got := unjoined(widest(x)); got != "ベースステーションの" {
		t.Errorf("%q", got)
	}
	if evenly(words.Japanese, x, 17) != s.Balance(false) || evenly(words.English, "Look at it", 17) != s.Balance(true) {
		t.Error("the wrong lines are made even")
	}
}
