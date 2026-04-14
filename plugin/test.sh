#!/bin/bash
#
# Run unit tests for the Smart Segmentation plugin.
#
# Compiles Smart_Segmentation.java + SmartSegmentationQCTest.java (ij.jar
# needed only for compilation — the tests themselves exercise the pure QC
# math and never call into ImageJ).
#
# Usage:
#   ./test.sh                          # auto-detect Fiji location
#   ./test.sh /path/to/Fiji.app        # specify Fiji location
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC_DIR="$SCRIPT_DIR/src"
TEST_DIR="$SCRIPT_DIR/test"
BUILD_DIR="$SCRIPT_DIR/build-test"

# --- Locate Fiji (same logic as build.sh) ---
if [ -n "${1:-}" ]; then
    FIJI_DIR="$1"
elif [ -d "$HOME/workspace/Fiji" ]; then
    FIJI_DIR="$HOME/workspace/Fiji"
elif [ -d "/Applications/Fiji.app" ]; then
    FIJI_DIR="/Applications/Fiji.app"
elif [ -d "$HOME/Fiji.app" ]; then
    FIJI_DIR="$HOME/Fiji.app"
else
    echo "ERROR: Cannot find Fiji. Pass the path as an argument:"
    echo "  ./test.sh /path/to/Fiji"
    exit 1
fi

IJ_JAR=$(find "$FIJI_DIR" -name "ij-*.jar" -o -name "ij.jar" 2>/dev/null | head -1)
if [ -z "$IJ_JAR" ]; then
    echo "ERROR: Cannot find ij.jar inside $FIJI_DIR"
    exit 1
fi

FIJI_JAVAC=$(find "$FIJI_DIR/java" -name "javac" 2>/dev/null | head -1)
if [ -n "$FIJI_JAVAC" ]; then
    JAVAC="$FIJI_JAVAC"
    JAVA="$(dirname "$FIJI_JAVAC")/java"
else
    JAVAC="javac"
    JAVA="java"
fi

# --- Compile source + test together ---
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"

echo "Compiling plugin source..."
"$JAVAC" -cp "$IJ_JAR" -d "$BUILD_DIR" "$SRC_DIR"/Smart_Segmentation.java

echo "Compiling tests..."
"$JAVAC" -cp "$IJ_JAR:$BUILD_DIR" -d "$BUILD_DIR" "$TEST_DIR"/SmartSegmentationQCTest.java

# --- Run ---
echo ""
echo "Running tests..."
echo "─────────────────────────────"
"$JAVA" -ea -cp "$IJ_JAR:$BUILD_DIR" SmartSegmentationQCTest
