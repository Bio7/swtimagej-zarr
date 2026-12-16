#!/bin/bash
# Starts SWTImageJ (compiled from its sources, e.g. the pyramid-view branch) with the Zarr
# Reader plugin and test data, in the folder run/ (not in git).
#
#   ./run-dev.sh            build what is missing and start
#   ./run-dev.sh rebuild    compile SWTImageJ and the plugin again, then start
#   ./run-dev.sh pyramid    start and open the big test pyramid in the pyramid view
#
# Settings (environment variables):
#   SWTIMAGEJ        the SWTImageJ project (default: ../SWTImageJ/org.eclipse.swt.imagej)
#   ECLIPSE_PLUGINS  a folder with the Eclipse/SWT jars SWTImageJ needs
#                    (default: /Applications/Bio7.app/Contents/Eclipse/plugins)
set -e
cd "$(dirname "$0")"
HERE=$(pwd)
SWTIJ=${SWTIMAGEJ:-$HERE/../SWTImageJ/org.eclipse.swt.imagej}
ECL=${ECLIPSE_PLUGINS:-/Applications/Bio7.app/Contents/Eclipse/plugins}
RUN=$HERE/run
CORE=$RUN/core-classes
[ -d "$SWTIJ/src/ij" ] || { echo "SWTImageJ sources not found: $SWTIJ (set SWTIMAGEJ)"; exit 1; }
[ -d "$ECL" ] || { echo "Eclipse plugins not found: $ECL (set ECLIPSE_PLUGINS)"; exit 1; }
LIBS="$ECL/*"
[ "$1" = rebuild ] && rm -rf "$CORE" "$RUN/plugin-classes"
mkdir -p "$RUN/plugins/jars" "$RUN/testdata"

# 1. SWTImageJ from its sources (with the resources of src/)
if [ ! -f "$CORE/ij/ImageJ.class" ]; then
	echo "Compiling SWTImageJ ($(cd "$SWTIJ/.." && git branch --show-current 2>/dev/null))..."
	mkdir -p "$CORE"
	(cd "$SWTIJ/src" && find . -name "*.java" > "$RUN/sources.txt" && \
		javac -nowarn -encoding UTF-8 -proc:none -d "$CORE" -cp "$LIBS" @"$RUN/sources.txt" 2>&1 | grep -v "^Note\|^Hinweis" || true)
	(cd "$SWTIJ/src" && find . -type f ! -name "*.java" ! -name ".DS_Store" -exec cp --parents {} "$CORE" \; 2>/dev/null || \
		find . -type f ! -name "*.java" ! -name ".DS_Store" | while read f; do mkdir -p "$CORE/$(dirname "$f")"; cp "$f" "$CORE/$f"; done)
	[ -f "$CORE/ij/ImageJ.class" ] || { echo "SWTImageJ did not compile"; exit 1; }
fi

# 2. The plugin and its libraries (zarr-java from Maven)
if [ ! -f "$RUN/plugins/Zarr_Reader_SWT.jar" ] || [ ! -d "$RUN/plugin-classes" ]; then
	echo "Building the Zarr Reader plugin..."
	ls target/jars/zarr-java-*.jar >/dev/null 2>&1 || mvn -q dependency:copy-dependencies -DoutputDirectory=target/jars -DincludeScope=runtime
	rm -rf "$RUN/plugin-classes" && mkdir -p "$RUN/plugin-classes"
	ZCP="$CORE:$LIBS:$(ls target/jars/*.jar | tr '\n' ':')"
	javac -nowarn -d "$RUN/plugin-classes" -cp "$ZCP" src/main/java/zarrswt/*.java
	cp src/main/resources/plugins.config "$RUN/plugin-classes/"
	jar cf "$RUN/plugins/Zarr_Reader_SWT.jar" -C "$RUN/plugin-classes" .
	cp target/jars/*.jar "$RUN/plugins/jars/"
fi

# 3. Test data (written with zarr-java)
if [ ! -d "$RUN/testdata/big_v05.ome.zarr" ]; then
	echo "Writing the test data..."
	mkdir -p "$RUN/test-classes"
	TCP="$RUN/plugin-classes:$CORE:$LIBS:$(ls target/jars/*.jar | tr '\n' ':')"
	javac -nowarn -d "$RUN/test-classes" -cp "$TCP" src/test/java/zarrswt/*.java
	java -cp "$RUN/test-classes:$TCP" zarrswt.MakeTestData "$RUN/testdata" 2>&1 | grep -v "^WARNING"
fi

# 4. Start in run/ (its plugins folder; the configuration and LUTs of SWTImageJ)
cp "$SWTIJ/IJ_Props.txt" "$RUN/"
[ -e "$RUN/luts" ] || ln -s "$SWTIJ/luts" "$RUN/luts"
[ -e "$RUN/macros" ] || mkdir -p "$RUN/macros"
cd "$RUN"
ARGS=()
[ "$1" = pyramid ] && ARGS=(-eval "call(\"zarrswt.Zarr_Reader.open\", \"$RUN/testdata/big_v05.ome.zarr\", \"auto\", \"true\", \"true\");")
FIRST=""
[ "$(uname)" = Darwin ] && FIRST=-XstartOnFirstThread
echo "Test data: $RUN/testdata (File > Import > Zarr (SWT)...)"
exec java $FIRST --enable-native-access=ALL-UNNAMED -cp "$CORE:$LIBS" ij.ImageJ "${ARGS[@]}"
