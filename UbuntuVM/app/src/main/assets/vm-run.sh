#!/bin/sh
# Runs a program from its source code: vm-run [--input FILE] FILE [ARGUMENTS...]. Compiles it first if its language needs that.
# Prints nothing of its own but what a compiler says. Exit code: the program's own, 125 if it could not be compiled, 127 if its language is missing.
# Installed by the Virtual Machine app, which rewrites this file at every start.
say() { echo "$*" >&2; }
no() { say "$*"; exit 125; }
input=
while :; do case $1 in --input) input=$2; shift 2;; --) shift; break;; *) break;; esac; done
[ -n "$1" ] || { say "Use it like this: vm-run FILE"; exit 125; }
case $input in ""|/*) ;; *) input=$PWD/$input;; esac   # before the folder changes
file=$1; shift
[ -d "$file" ] && for f in Cargo.toml go.mod package.json mix.exs CMakeLists.txt Makefile makefile; do [ -f "$file/$f" ] && { file=$file/$f; break; }; done
[ -f "$file" ] || no "There is no file $file."
case $file in */*) cd "${file%/*}/" || exit 125;; esac; dir=$PWD
name=${file##*/} base=${name%.*} ext=${name##*.}
[ "$ext" = "$name" ] && ext=
[ -z "$input" ] || { [ -r "$input" ] && exec < "$input"; } || no "There is no file $input."

ulimit -c 0 2>/dev/null   # a crash leaves no memory dump in the project
export GCC_URLS= PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 PYTHONPYCACHEPREFIX=/tmp/vm-run/python GUILE_AUTO_COMPILE=0 ERL_CRASH_DUMP=/dev/null NODE_NO_WARNINGS=1 DOTNET_CLI_TELEMETRY_OPTOUT=1 CGO_ENABLED=${CGO_ENABLED:-0}

# Pictures and windows: with VM_PICTURES (the app sets it) charts are saved there. Otherwise windows open on the desktop if that is running.
tools=/usr/local/share/virtual-machine
[ -n "$DISPLAY$VM_PICTURES" ] || { [ -S /tmp/.X11-unix/X1 ] && [ -e /run/user/0 ] && grep -qsaE 'Xvnc|Xtigervnc' /proc/[0-9]*/comm && export DISPLAY=:1; }
[ -n "$DISPLAY$VM_PICTURES" ] || VM_PICTURES=/tmp/vm-run/pictures
[ -z "$VM_PICTURES" ] || { export VM_PICTURES; mkdir -p "$VM_PICTURES"; }

# Compiled programs are kept in a folder for each source file, together with a sum of everything they were made of.
hash() { sha256sum 2>/dev/null | cut -c1-20; }
out=; place() { out=/tmp/vm-run/$(printf %s "$dir/$name" | hash); }
fresh() { # what went into it... : true if the last result still fits
  [ -n "$out" ] || place
  sum=$({ echo "$*"; for f; do [ -f "$f" ] && cat "$f"; done; } | hash)
  [ "$(cat "$out/sum" 2>/dev/null)" = "$sum" ] && return 0
  rm -rf "/tmp/vm-run/${out##*/}"; mkdir -p "$out"; return 1
}
made() { echo "$sum" > "$out/sum"; }
need() { # name, program...: the first one that is there
  label=$1; shift
  for tool; do case $tool in /*) [ -e "$tool" ] && return;; *) command -v "$tool" >/dev/null 2>&1 && return;; esac; done
  say "$label is not installed in this machine yet."; exit 127
}
run() { exec "$@"; }

project=; case $dir in /root/code|/root|/tmp|/sdcard*) ;; *) project=1;; esac   # these hold single files that have nothing to do with each other
# The other files of a project that have no start of their own. $1: how a start looks, the rest: which files.
helpers() { [ -n "$project" ] || return; look=$1; shift; for f; do [ -f "$f" ] && [ "$f" != "$name" ] && ! grep -qE "$look" "$f" && printf '%s\n' "$f"; done; }
starter() { # if the open file has no start, the one file of the project that has: $1 like above
  grep -qE "$1" "$name" && return; [ -n "$project" ] || return; look=$1; shift
  for f; do [ -f "$f" ] && grep -qE "$look" "$f" && { name=${f#./}; base=${name%.*} out=; return; }; done
}
NL='
'
lines() { IFS=$NL; }   # splits $(...) at line ends only

# Learners wait for the start of small programs, not for the speed of long ones.
JAVA="-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xshare:auto -XX:-UsePerfData"
fast() { # name: options that depend on the version of Java, asked once. The snapshot of loaded classes halves the start of a compiler from the second time on
  mkdir -p /tmp/vm-run; f=/tmp/vm-run/java.$1
  [ -s "$f" ] && [ "$f" -nt "$(readlink -f "$(command -v java)")" ] || {
    v=$(java -version 2>&1 | sed -n 's/^[^"]*version "\([0-9]*\).*/\1/p'); o=
    [ "${v:-0}" -ge 19 ] && o="-XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=/tmp/vm-run/$1.jsa -Xlog:cds=off -Xlog:cds+dynamic=off"
    [ "${v:-0}" -ge 24 ] && o="$o -Xlog:aot=off --enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"
    echo "$o" > "$f"; }
  JAVA="$JAVA $(cat "$f")"
}
alone() { # like fast, but a program that uses files next to it needs its folder in the class path, and Java makes no snapshot of folders
  n=$1; shift; here=; [ $# -le 1 ] || here=:.; [ -n "$here" ] || fast "$n"
}
jmain() { # finds the class with the start of a Java program
  awk -v base="$base" '
    { s = $0; gsub(/"([^"\\]|\\.)*"/, "\"\"", s); gsub(/\047([^\047\\]|\\.)\047/, "0", s)
      if (c) { if (match(s, /\*\//)) { s = substr(s, RSTART + 2); c = 0 } else next }
      while (match(s, /\/\*/)) { a = substr(s, 1, RSTART - 1); r = substr(s, RSTART + 2); if (match(r, /\*\//)) s = a " " substr(r, RSTART + 2); else { s = a; c = 1 } }
      sub(/\/\/.*/, "", s)
      if (s ~ /^[ \t]*package[ \t]/) { p = s; sub(/^[ \t]*package[ \t]+/, "", p); sub(/[ \t]*;.*/, "", p); p = p "." }
      if (d == 0 && match(s, /(^|[ \t])(class|interface|enum|record)[ \t]+[A-Za-z_$][A-Za-z0-9_$]*/)) { k = substr(s, RSTART, RLENGTH); sub(/.*[ \t]/, "", k) }
      if (s ~ /void[ \t]+main[ \t]*\(/ && !m) m = (d == 0 && k == "") ? base : k
      n = length(s); for (i = 1; i <= n; i++) { ch = substr(s, i, 1); if (ch == "{") d++; else if (ch == "}") { d--; if (d == 0) last = k } }
    } END { print p (m ? m : base) }' "$1"
}
jars() { for j in "$dir"/lib/*.jar "$dir"/*.jar; do [ -f "$j" ] && printf ':%s' "$j"; done; }

# Libraries that programs name with #include, and more options in a line such as:  // vm-run: -lfoo
libs() {
  sed -n 's/^.*vm-run: *\(-.*\)$/\1/p' "$@" | tr ' ' '\n'
  grep -hoE '^ *#(include|import) *<[^>]+>' "$@" | sed 's/.*<//; s/>//' | sort -u | while read -r h; do case $h in
    ncurses*|curses.h) echo -lncursesw;; sqlite3.h) echo -lsqlite3;; curl/*) echo -lcurl;; zlib.h) echo -lz;; openssl/*) echo -lssl; echo -lcrypto;; readline/*) echo -lreadline;;
    SDL2/*) echo -lSDL2;; GL/*) echo -lGL;; GLFW/*) echo -lglfw;; X11/*) echo -lX11;; gmp*.h) echo -lgmp;;
  esac; done
}
csource() { # compiler, what a start looks like, options, files of this kind...
  c=$1 start=$2 opts=$3; shift 3
  starter "$start" "$@"; lines
  set -- "$name" $(helpers "$start" "$@")
  colour=auto; [ -t 2 ] && colour=always
  fresh "$@" ./*.h ./*.hpp $opts || {
    IFS=' '; set -- $opts -g -O0 -Wall -fdiagnostics-color=$colour "$@"; lines
    "$c" -o "$out/run" "$@" -I. $(libs "$name" 2>/dev/null) -lm || exit 125
    made; }
}

line1=$(head -n 1 "$name" 2>/dev/null | tr -d '\0\r')
# What a file name leaves open is in the file.
case $ext in
  m) grep -qE '^[[:space:]]*(#import|#include|@interface|@implementation|int main)' "$name" && ext=mm;;
  pl) grep -qE '^[a-z][A-Za-z0-9_]*(\(.*\))?[[:space:]]*(:-|\.[[:space:]]*$)|^:-' "$name" && ! grep -qE '^(use|my|#!.*perl)' "$name" && ext=pro;;
  sh|bash) case $line1 in "#!"*bash*|"#!"*/sh*|"#!"*"env sh"*) ;; "#!"*) ext=;; esac;;
esac
case $name in
  Cargo.toml) ext=cargo;; go.mod) ext=go;; package.json) ext=npm;; mix.exs) ext=mix;; Makefile|makefile|GNUmakefile) ext=make;; CMakeLists.txt) ext=cmake;; Rakefile) need Ruby rake; run rake "$@";;
esac
up() { d=$dir; while [ "$d" != / ] && [ "$d" != /root/code ] && [ "$d" != /root ]; do [ -f "$d/$1" ] && return; d=${d%/*}; [ -n "$d" ] || break; done; return 1; }   # the project's folder that has this file

case $ext in
py|pyw) need Python python3
  [ -n "$VM_PICTURES" ] && export MPLBACKEND=module://vm_pictures PYTHONPATH="$tools/python${PYTHONPATH:+:$PYTHONPATH}"
  run python3 "$name" "$@";;
ipynb) no "A notebook cannot run here. Copy its code into a file that ends with .py.";;
js|mjs|cjs) need JavaScript node nodejs; run "$tool" --max-old-space-size=512 "$name" "$@";;
npm) need "npm, which starts projects like this," npm
  [ -d node_modules ] || ! grep -q '"dependencies"\|"devDependencies"' package.json || npm install --no-audit --no-fund >&2 || exit 125
  run npm run --silent start -- "$@";;
ts|mts|cts) need TypeScript tsc; need TypeScript node nodejs
  # Newer versions of TypeScript need to be told where the system keeps the descriptions of Node.js.
  t=; for d in /usr/share/nodejs/@types /usr/lib/nodejs/@types "$dir/node_modules/@types" /usr/local/lib/node_modules/@types /usr/lib/node_modules/@types; do [ -d "$d/node" ] && t="--types node --typeRoots $d" && break; done
  fresh "$name" ./*.ts || {
    p=; [ -t 1 ] && p=--pretty
    tsc --version | grep -qE ' [6-9]\.' && t="$t --ignoreDeprecations 6.0 --rootDir ."
    tsc $p --target es2020 --module commonjs --strict --esModuleInterop --skipLibCheck --noEmitOnError --sourceMap $t --outDir "$out" "$name" || { rm -rf "$out"; exit 125; }
    ln -s "$dir/node_modules" "$out/node_modules"; made; }
  need TypeScript node nodejs
  s=; "$tool" --help | grep -q -- --enable-source-maps && s=--enable-source-maps
  j=$out/$base.js; case $ext in mts) j=$out/$base.mjs;; cts) j=$out/$base.cjs;; esac
  run "$tool" $s "$j" "$@";;
html|htm|css|svg) no "Web pages open in the app's preview, not in the machine.";;
c) need C gcc; csource gcc '(^|[^A-Za-z_])main *\(' -std=gnu17 ./*.c; run "$out/run" "$@";;
cpp|cc|cxx|c++) need C++ g++
  std=-std=gnu++20; [ "$(g++ -dumpversion | cut -d. -f1)" -ge 11 ] || std=-std=gnu++2a
  csource g++ '(^|[^A-Za-z_])main *\(' $std ./*.cpp ./*.cc ./*.cxx; run "$out/run" "$@";;
h|hpp|hh|hxx) no "This file only describes things for others. Run the one that has main in it.";;
mm) need Objective-C gcc
  echo '#import <objc/objc.h>' | gcc -x objective-c -fsyntax-only - 2>/dev/null || { say "Objective-C is not installed in this machine yet."; exit 127; }
  fresh "$name" ./*.h || {
    if command -v gnustep-config >/dev/null; then f="$(gnustep-config --objc-flags | sed 's/-MMD//; s/-MP//') $(gnustep-config --base-libs)"; else f=-lobjc; fi
    gcc -x objective-c -o "$out/run" "$name" -g -O0 -Wall $f -std=gnu17 -lm || exit 125; made; }
  run "$out/run" "$@";;
s|S|asm)
  if [ "$ext" = asm ] && grep -qiE '^ *(section|global|bits|extern) ' "$name"; then
    need "NASM (the package nasm)" nasm
    [ "$(uname -m)" = x86_64 ] || no "This is written for PC processors. The phone has an ARM processor, which needs a file that ends with .S."
    fresh "$name" || { nasm -f elf64 -g -o "$out/a.o" "$name" && { if grep -qi '_start' "$name"; then ld -o "$out/run" "$out/a.o"; else gcc -no-pie -o "$out/run" "$out/a.o"; fi; } || exit 125; made; }
  else
    need Assembly gcc
    n=; grep -qE '(globl|global)[[:space:]]+_start' "$name" && n=-nostdlib
    fresh "$name" || { gcc -x assembler-with-cpp -g $n -static-pie -o "$out/run" "$name" 2>/dev/null || gcc -x assembler-with-cpp -g $n -o "$out/run" "$name" || exit 125; made; }
  fi; run "$out/run" "$@";;
java) need Java javac
  p=$(sed -n 's/^ *package  *\([A-Za-z0-9_.]*\) *;.*/\1/p' "$name" | head -1); root=$dir
  [ -z "$p" ] || root=${dir%/$(echo "$p" | tr . /)}
  place; start='void +main *\('
  lines; set -- "$#" "$@" "$name" $(helpers "$start" ./*.java); n=$1; shift
  args=; i=0; while [ $i -lt "$n" ]; do args="$args$1$NL"; shift; i=$((i + 1)); done
  cp=$out$(jars); lines
  fresh "$@" $(find "$root" -name '*.java' -size -200k 2>/dev/null | head -200) || {
    IFS=' '; for o in $JAVA; do set -- "-J$o" "$@"; done; lines
    javac "$@" -encoding UTF-8 -g -Xlint:-options -Xlint:unchecked -cp "$cp" -sourcepath "$root" -d "$out" || exit 125; made; }
  m=$(jmain "$name"); IFS=' '; set -- $JAVA; lines
  run java "$@" -cp "$cp" "$m" $args;;
jsh) need Java jshell; run jshell "$name" "$@";;
kt|kts) need Kotlin /opt/kotlin/lib/kotlin-compiler.jar kotlinc; need Java java
  K=$JAVA; lib=/opt/kotlin/lib
  if [ -e $lib/kotlin-compiler.jar ]; then
    kc() { ( fast kotlin; unset IFS; exec java $JAVA -Xmx768m -Dkotlin.home=/opt/kotlin -cp "$lib/kotlin-compiler.jar:$lib/kotlin-stdlib.jar:$lib/kotlin-script-runtime.jar:$lib/kotlin-reflect.jar:$lib/kotlinx-coroutines-core-jvm.jar:$lib/annotations-13.0.jar:$lib/trove4j.jar:$lib/kotlin-daemon-client.jar" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -kotlin-home /opt/kotlin "$@" ); }
    std=$lib/kotlin-stdlib.jar:$lib/kotlin-reflect.jar:$lib/kotlinx-coroutines-core-jvm.jar
  else
    kc() { kotlinc "$@"; }; h=$(dirname "$(dirname "$(readlink -f "$(command -v kotlinc)")")"); std=$h/lib/kotlin-stdlib.jar:$h/lib/kotlin-reflect.jar
  fi
  [ "$ext" = kts ] && { kc -script "$name" -- "$@"; exit $?; }
  start='fun +main *\('
  [ -n "$project" ] && starter "$start" ./*.kt
  lines; h=$(helpers "$start" ./*.kt)
  fresh "$name" $h || { kc -nowarn -cp "$std$(jars)" -d "$out" "$name" $h 2>&1 >/dev/null | grep -vE '^(warning|WARNING):' >&2; [ -n "$(find "$out" -name '*.class' | head -1)" ] || { rm -rf "$out"; exit 125; }; made; }
  p=$(sed -n 's/^ *package  *\([A-Za-z0-9_.]*\).*/\1./p' "$name" | head -1)
  m=$(sed -n 's/^ *@file:JvmName("\([^"]*\)").*/\1/p' "$name" | head -1)
  [ -n "$m" ] || m=$(printf %s "$base" | sed 's/[^A-Za-z0-9_]/_/g' | awk '{ print toupper(substr($0, 1, 1)) substr($0, 2) "Kt" }')
  IFS=' '; run java $K -cp "$out:$std$(jars)" "$p$m" "$@";;
scala|sc) need Scala /opt/scala/bin/scalac; need Java java
  fast scala; std=$(find /opt/scala -name '*.jar' | grep -E '/(scala-library|scala3-library_3)[-.0-9a-z]*\.jar$' | tr '\n' ':'); all=$(find /opt/scala/lib /opt/scala/maven2 -name '*.jar' 2>/dev/null | grep -vE 'scaladoc|sources|javadoc|/cli' | tr '\n' ':')
  start='@main|def +main *\(|extends +App'
  lines; h=$(helpers "$start" ./*.scala); IFS=' '
  colour=never; [ -t 2 ] && colour=always
  fresh "$name" $h || { java $JAVA -Xss4m -Xmx768m -cp "$all" dotty.tools.dotc.Main -color $colour -classpath "$std" -d "$out" "$name" $h || exit 125; made; }
  # A function marked with @main becomes a class with its name, and an object has its own.
  p=$(sed -n 's/^ *package  *\([A-Za-z0-9_.]*\).*/\1./p' "$name" | head -1)
  m=$(sed -n 's/^ *@main  *def  *\([A-Za-z0-9_]*\).*/\1/p' "$name" | head -1)
  [ -n "$m" ] || m=$(awk '/^ *(case +)?object +/ { o = $0; sub(/^ *(case +)?object +/, "", o); sub(/[^A-Za-z0-9_].*/, "", o); if ($0 ~ /extends +App/) { print o; exit } } /def +main *\(/ { print o; exit }' "$name")
  run java -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:-UsePerfData -cp "$out:$std$(jars)" "$p$m" "$@";;
groovy|gvy) need Groovy /opt/groovy/lib/groovy-ant*.jar; need Java java; alone groovy ./*.groovy
  run java $JAVA -cp "/opt/groovy/lib/*$here$(jars)" groovy.ui.GroovyMain "$name" "$@";;
clj|cljc) need Clojure /usr/share/java/clojure.jar clojure; [ -e /usr/share/java/clojure.jar ] || run clojure "$name" "$@"
  alone clojure ./*.clj; cp=; for j in clojure spec.alpha core.specs.alpha; do [ -e /usr/share/java/$j.jar ] && cp=$cp${cp:+:}/usr/share/java/$j.jar; done
  run java $JAVA -cp "$cp$here$(jars)" clojure.main "$name" "$@";;
cs) need C# mcs; need C# mono
  start='static .*Main *\('; starter "$start" ./*.cs; lines
  set -- "$#" "$@" "$name" $(helpers "$start" ./*.cs); n=$1; shift
  args=; i=0; while [ $i -lt "$n" ]; do args="$args$1$NL"; shift; i=$((i + 1)); done
  fresh "$@" || { mcs -debug -langversion:latest -out:"$out/run.exe" -r:System.Core "$@" || exit 125; made; }
  run mono --debug "$out/run.exe" $args;;
go) need Go go; export GOFLAGS=${GOFLAGS:--buildvcs=false} GOTELEMETRY=off
  if up go.mod; then
    place; mkdir -p "$out"; { [ "$name" = go.mod ] || grep -q '^package main' "$name"; } || dir=$d
    (cd "$dir" && command go build -o "$out/run" .) || exit 125
  else
    lines; h=$(helpers '^func main *\(' ./*.go | grep -v _test.go)
    fresh "$name" $h || { command go build -o "$out/run" "$name" $h || exit 125; made; }
  fi; run "$out/run" "$@";;
rs|cargo) need Rust rustc; colour=never; [ -t 2 ] && colour=always
  if [ "$ext" = cargo ] || { up Cargo.toml && case $dir in "$d"/src*) ;; *) false;; esac; }; then
    need Rust cargo; [ "$ext" = cargo ] && d=$dir
    export CARGO_TARGET_DIR=/tmp/vm-run/cargo-$(printf %s "$d" | hash)
    b=; case $dir/$name in "$d"/src/bin/*) b="--bin $base";; esac
    cargo build --quiet --color $colour --manifest-path "$d/Cargo.toml" $b || exit 125
    run cargo run --quiet --manifest-path "$d/Cargo.toml" $b -- "$@"
  fi
  e=2021; case $(rustc --version) in "rustc 1."[1-4]*|"rustc 1.5"[0-5]*) e=2018;; esac
  fresh "$name" || { rustc --edition $e -g --color $colour -o "$out/run" "$name" || exit 125; made; }
  run "$out/run" "$@";;
swift) need Swift swiftc; start='zzz'
  fresh "$name" || { swiftc -g -Onone -module-cache-path /tmp/vm-run/swift -o "$out/run" "$name" || exit 125; made; }
  run "$out/run" "$@";;
php|phtml) need PHP php php84; run "$tool" -d display_errors=stderr -d log_errors=0 -d html_errors=0 "$name" "$@";;
rb) need Ruby ruby; run ruby -W1 "$name" "$@";;
sql) need SQL sqlite3
  m=-box; sqlite3 -box :memory: 'select 1' >/dev/null 2>&1 || m=-column
  place; mkdir -p "$out"; mark=$(printf %s "$name" | sed 's/[&/\]/\\&/g')
  # SQLite tells the line but not the file.
  { { sqlite3 -batch -bail -header $m "${1:-:memory:}" < "$name"; echo $? > "$out/code"; } 2>&1 >&3 | sed -u -E "s/^(.*)near line ([0-9]+):/$mark:\2: \1near line \2:/" >&2; } 3>&1
  exit "$(cat "$out/code")";;
m) need Octave octave-cli octave; export OCTAVE_HISTFILE=/dev/null
  [ -n "$XDG_RUNTIME_DIR" ] || export XDG_RUNTIME_DIR=/tmp/vm-run
  o=octave-cli charts=0
  if [ -n "$VM_PICTURES" ] && grep -qE '(^|[^a-z_])(plot|figure|surf|mesh|bar|hist|contour|plot3|semilog[xy]|loglog|pie|imshow|imagesc|scatter|area|stairs|stem|polar|errorbar|fplot|ezplot|line|fill|patch)3? *(\(|;|$)' "$name"; then
    export QT_QPA_PLATFORM=offscreen GNUTERM=dumb; charts=1
  fi
  run $o --quiet --no-history --path "$tools/octave" --eval "vm_run('$(printf %s "$name" | sed "s/'/''/g")', $charts)";;
r|R) need R Rscript
  # Saves charts as pictures, and tells the line of a mistake.
  export VM_FILE="$name"
  run Rscript --no-save --no-restore -e 'options(keep.source = TRUE, show.error.locations = TRUE); if (nzchar(Sys.getenv("VM_PICTURES"))) options(device = function(...) grDevices::png(file.path(Sys.getenv("VM_PICTURES"), paste0("picture-", format(Sys.time(), "%H%M%S"), "-%02d.png")), width = 1000, height = 750, res = 120)); source(Sys.getenv("VM_FILE"), print.eval = TRUE)' "$@";;
jl) need Julia julia; run julia --startup-file=no --color=$([ -t 1 ] && echo yes || echo no) -O1 "$name" "$@";;
dart) need Dart dart; run dart --disable-analytics run "$name" "$@" ;;
lua) need Lua lua lua5.4 lua5.3; run "$tool" "$name" "$@";;
pl|pm|t) need Perl perl; run perl "$name" "$@";;
hs|lhs) need Haskell ghc
  fresh "$name" ./*.hs || { colour=never; [ -t 2 ] && colour=always
    ghc -v0 -O0 -Wall -Wno-missing-signatures -Wno-type-defaults -Wno-name-shadowing -Wno-unused-do-bind -Wno-incomplete-patterns -fdiagnostics-color=$colour -outputdir "$out" -o "$out/run" "$name" || exit 125; made; }
  run "$out/run" "$@";;
zig) need Zig zig
  fresh "$name" ./*.zig || { zig build-exe "$name" -femit-bin="$out/run" --cache-dir "$out/cache" --global-cache-dir /tmp/vm-run/zig || exit 125; made; }
  run "$out/run" "$@";;
nim) need Nim nim
  fresh "$name" ./*.nim || { nim c --hints:off --verbosity:0 --stackTrace:on --lineTrace:on --nimcache:"$out/c" -o:"$out/run" "$name" || exit 125; made; }
  run "$out/run" "$@";;
f|for|f90|f95|f03|f08|F90) need Fortran gfortran; starter '^ *(program|PROGRAM|Program) ' ./*.f90
  colour=never; [ -t 2 ] && colour=always; lines; h=$(helpers '^ *(program|PROGRAM|Program) ' ./*.f90)
  fresh "$name" $h || { gfortran -g -O0 -Wall -fcheck=all -fdiagnostics-color=$colour -J "$out" -o "$out/run" $h "$name" || exit 125; made; }
  run "$out/run" "$@";;
pas|pp|lpr) need Pascal fpc
  fresh "$name" ./*.pas || { fpc -v0ew -l- -g -gl -Sh -FU"$out" -FE"$out" -o"$out/run" "$name" >&2 || exit 125; made; }
  run "$out/run" "$@";;
d) need D ldc2; lines; h=$(helpers '(void|int) +main *\(' ./*.d)
  fresh "$name" $h || { ldc2 -g -I. -od="$out" -of="$out/run" "$name" $h || exit 125; made; }
  run "$out/run" "$@";;
adb|ads) need Ada gnatmake
  fresh "$name" ./*.ad[bs] || { gnatmake -q -g -gnatwn -D "$out" -o "$out/run" "$name" >&2 || exit 125; made; }
  run "$out/run" "$@";;
cob|cbl) need COBOL cobc
  f=; grep -qiE '^ {0,6}(IDENTIFICATION|ID) +DIVISION' "$name" && f=-free
  fresh "$name" ./*.cpy || { cobc -x $f -g -o "$out/run" "$name" || exit 125; made; }
  run "$out/run" "$@";;
ml) need OCaml ocamlopt ocamlc
  fresh "$name" ./*.ml ./*.mli || { cp ./*.ml ./*.mli "$out" 2>/dev/null; (cd "$out" && "$tool" -g -o run $(for m in $(sed -nE 's/^ *open +([A-Za-z0-9_]+).*/\1/p' "$name"); do l=$(printf %s "$m" | awk '{ print tolower(substr($0, 1, 1)) substr($0, 2) ".ml" }'); [ -f "$l" ] && echo "$l"; done) "$name") || exit 125; made; }
  run "$out/run" "$@";;
exs|ex) need Elixir elixir; up mix.exs && { cd "$d" && run mix run "$dir/$name" "$@"; }; run elixir "$name" "$@";;
mix) need Elixir mix; run mix run "$@";;
erl|escript) need Erlang erl
  case $line1 in "#!"*) run escript "$name" "$@";; esac
  need Erlang erlc; fresh "$name" ./*.hrl || { erlc -o "$out" "$name" >&2 || exit 125; made; }
  m=$(sed -n 's/^ *-module( *\([A-Za-z0-9_]*\) *).*/\1/p' "$name"); f=main; grep -qE '^main *\(' "$name" || f=start
  export VM_ARGS="$*"; a=; grep -qE "^$f *\( *\)" "$name" || a='string:lexemes(os:getenv("VM_ARGS", ""), " ")'
  run erl -noinput -noshell -boot start_clean -pa "$out" -kernel logger_level none -eval "try $m:$f($a) of _ -> init:stop(0) catch C:R:S -> io:format(standard_error, \"~ts~n\", [erl_error:format_exception(C, R, S)]), init:stop(1) end.";;
lisp|lsp|cl) need "Common Lisp" sbcl; export VM_FILE="$name"; run sbcl --noinform --no-sysinit --no-userinit --disable-debugger --load "$tools/lisp/vm-run.lisp" --quit --end-toplevel-options "$name" "$@";;
scm|ss) need Scheme guile guile-3.0 guile3.0
  # Compiled programs can tell the line of a mistake.
  fresh "$name" ./*.scm || { VM_FILE=$name VM_OUT=$out/run.go "$tool" --no-auto-compile -c '(use-modules (system base compile)) (compile-file (getenv "VM_FILE") #:output-file (getenv "VM_OUT") #:optimization-level 1 #:warning-level 1)' > /dev/null || exit 125; made; }
  export VM_OUT="$out/run.go"; run "$tool" --no-auto-compile -c '(load-compiled (getenv "VM_OUT"))' "$@";;
rkt) need Racket racket; run racket "$name" "$@";;
pro|prolog|plg) need Prolog swipl
  grep -q 'initialization(main' "$name" && run swipl "$name" "$@"
  grep -qE '^main *(:-|\.)' "$name" && run swipl -q -g main -t halt "$name" -- "$@"
  run swipl -q "$name" -- "$@";;
tcl) need Tcl tclsh tclsh8.6; run "$tool" "$name" "$@";;
fth|4th|fs) need Forth gforth; run gforth "$name" -e bye;;
awk) need Awk gawk; run gawk -f "$name" "$@";;
bas) need BASIC yabasic; run yabasic "$name" "$@";;
bf|b) need Brainfuck beef; run beef "$name";;
sh|bash) need Bash bash; run bash "$name" "$@";;
make|mk) need "Make" make; make -s -f "$name" "$@"; r=$?; [ $r = 2 ] && exit 125; exit $r;;
cmake) need CMake cmake; place; mkdir -p "$out"
  { cmake -S . -B "$out" -DCMAKE_BUILD_TYPE=Debug -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$out/bin" > "$out/log" 2>&1 && cmake --build "$out" >> "$out/log" 2>&1; } || { cat "$out/log" >&2; exit 125; }
  for f in "$out"/bin/*; do [ -f "$f" ] && [ -x "$f" ] && run "$f" "$@"; done; no "The project was built, but it makes no program that could run.";;
*) case $line1 in
    "#!"*) i=${line1#??}; i=${i# }; set -f; p=${i%% *}; case $p in */env) p=${i#* }; p=${p%% *};; esac
      need "${p##*/}" "$p" "${p##*/}"; set -- $i "./$name" "$@"; case $1 in */env) ;; *) shift; set -- "$tool" "$@";; esac; run "$@";;
    *) [ -x "$name" ] && [ "$(head -c 4 "$name" | tail -c 3)" = ELF ] && run "./$name" "$@"
      no "The ending of $name belongs to no language that can run here.";;
  esac;;
esac
