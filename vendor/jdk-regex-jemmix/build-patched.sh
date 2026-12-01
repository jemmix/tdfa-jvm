#!/usr/bin/env bash
# Rebuild the patched java.util.regex oracle module from the single committed
# pristine source (../archives/jdk26u-regex-<sha>.tar.gz, openjdk/jdk26u tag
# jdk-26.0.2-ga) plus the patches in patches/, applied in order.
#
#   vendor/jdk-regex-jemmix/build-patched.sh
#
# Compiles the files the patches touch (java/util/regex/Pattern.java,
# Matcher.java and jdk/internal/util/regex/Grapheme.java) as a java.base
# override (javac --patch-module) into openjdk-regex-exact-restore/ — a
# gitignored build output consumed by --patch-module on the fuzz fork ONLY
# (never a classpath, never the parity tests). Requires JDK >= 26 (the
# vendored sources use 26-only APIs). Ends with a semantics probe: one
# canonical case per patch must show its fix in effect, or the build fails.
set -euo pipefail
cd "$(dirname "$0")"

archive="$(ls ../archives/jdk26u-regex-*.tar.gz)"
if [ "$(printf '%s\n' "$archive" | wc -l)" -ne 1 ]; then
  echo "error: expected exactly one jdk26u-regex archive in ../archives/" >&2; exit 1
fi
if [ -f "$archive.sha256" ]; then
  if command -v sha256sum >/dev/null 2>&1; then actual=$(sha256sum "$archive" | awk '{print $1}')
  else actual=$(shasum -a 256 "$archive" | awk '{print $1}'); fi
  expected=$(awk '{print $1}' "$archive.sha256")
  if [ "$actual" != "$expected" ]; then
    echo "error: checksum mismatch for $archive" >&2; exit 1
  fi
fi

jdk_home="${JAVA_HOME:-}"
if [ -z "$jdk_home" ]; then
  jdk_home=$(java -XshowSettings:properties -version 2>&1 \
    | awk -F'= ' '/^[ +]*java\.home/{print $2; exit}')
fi
[ -n "$jdk_home" ] && [ -d "$jdk_home" ] \
  || { echo "error: no JDK home (set JAVA_HOME)" >&2; exit 1; }
# 26-only APIs in the vendored sources; a lower javac fails with confusing
# errors and lower-compiled classes would not load — fail with the reason.
jdk_ver=$("$jdk_home/bin/java" -version 2>&1 | head -1)
case "$jdk_ver" in
  *version\ \"2[6-9]\.*|*version\ \"[3-9][0-9]\.*) ;;
  *) echo "error: JDK >= 26 required to build the patched oracle, found: $jdk_ver" >&2; exit 1 ;;
esac

work=".build"
rm -rf "$work" "$PWD/openjdk-regex-exact-restore"
mkdir -p "$work/src" "$work/classes"
tar -xzf "$archive" -C "$work"
# AppleDouble guard (bsdtar-stamped xattrs become ._ files under GNU tar)
find "$work/src" -name '._*' -delete

for p in patches/*.patch; do
  echo "applying $(basename "$p")"
  (cd "$work" && patch -p1 --silent < "../$p")
done

"$jdk_home/bin/javac" --patch-module "java.base=$work/src" -d "$work/classes" \
  "$work"/src/java.base/share/classes/java/util/regex/*.java \
  "$work"/src/java.base/share/classes/jdk/internal/util/regex/Grapheme.java

# Semantics probe, not just a compile check: the canonical case of every
# patch, against the compiled module (single-file source launch, nothing
# written outside the build dir). On the stock JDK each case shows the bug.
cat > "$work/Probe.java" <<'EOF'
public class Probe {
    public static void main(String[] a) {
        int fixes = 0;
        // 0001 / JDK-8381696: a capture from an undone attempt is not reported
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:(\\A))*(\\n)").matcher("a\n");
        if (!m.find()) throw new AssertionError("probe: no match");
        if (m.group(1) != null) fail("0001", "g1 leaked from an undone attempt");
        fixes++;
        // 0002 / JDK-8396961: \b{g} scans from the previous match's end,
        // never from the quantifier nodes' matcher.last scratch
        java.util.regex.Matcher bomb = java.util.regex.Pattern.compile("\\X*\\b{g}9").matcher("a9");
        boolean found;
        try {
            found = bomb.find();
        } catch (RuntimeException e) {
            fail("0002", "\\X*\\b{g}9 on \"a9\" threw " + e);
            return;
        }
        if (!found || bomb.start() != 0 || bomb.end() != 2) fail("0002", "\\X*\\b{g}9 on \"a9\" did not match [0,2)");
        java.util.regex.Matcher loop = java.util.regex.Pattern.compile("(?:\\b{g}a)+").matcher("aa");
        if (!loop.find() || !loop.group().equals("aa")) fail("0002", "(?:\\b{g}a)+ on \"aa\" read the loop's scratch");
        fixes++;
        // 0003 / JDK-8394801: U+11720 and U+11721 are Other, not Spacing_Mark
        // ("a" + U+11720 is two clusters: U+11720 = \uD805\uDF20)
        if (!java.util.regex.Pattern.compile("\\X\\X").matcher("a\uD805\uDF20").find())
            fail("0003", "\"a\" + U+11720 joined into one cluster");
        fixes++;
        // 0004 / JDK-8394894: a code point cut by the region end is never consumed
        if (java.util.regex.Pattern.compile("\\X").matcher("\uD83D\uDE00x").region(0, 1).find())
            fail("0004", "\\X matched past the region end");
        if (java.util.regex.Pattern.compile("[^x]+").matcher("ab\uD835\uDD04cd").region(2, 3).find())
            fail("0004", "the greedy loop read a cut high half as one unit");
        fixes++;
        // 0005 / JDK-8393247: GB11's state follows every step, so a ZWJ
        // that follows a non-pictograph never joins: two clusters here, so
        // two \X cover the WHOLE input (matches() — an unanchored find()
        // would just restart at the first ZWJ and match either way)
        if (!java.util.regex.Pattern.matches("\\X\\X", "\uD83D\uDC4D\u200D\u200D\uD83D\uDC4D"))
            fail("0005", "pict ZWJ ZWJ pict is one cluster");
        fixes++;
        System.out.println("probe: " + fixes + " fixes active — patched engine built");
    }

    static void fail(String patch, String what) {
        System.out.println("probe: patch " + patch + " not in effect — " + what);
        System.exit(1);
    }
}
EOF
"$jdk_home/bin/java" --patch-module "java.base=$work/classes" "$work/Probe.java"

mv "$work/classes" openjdk-regex-exact-restore
rm -rf "$work"
echo "wrote vendor/jdk-regex-jemmix/openjdk-regex-exact-restore ($(find openjdk-regex-exact-restore -name '*.class' | wc -l | tr -d ' ') classes)"
