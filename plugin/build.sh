#!/bin/bash
#
# Build script for the Smart Segmentation Fiji plugin.
#
# Usage:
#   ./build.sh                          # auto-detect Fiji location
#   ./build.sh /path/to/Fiji.app        # specify Fiji location
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC_DIR="$SCRIPT_DIR/src"
BUILD_DIR="$SCRIPT_DIR/build"
JAR_NAME="smart-segmentation.jar"

# --- Locate Fiji ---
if [ -n "${1:-}" ]; then
    FIJI_DIR="$1"
elif [ -d "$HOME/workspace/Fiji" ]; then
    FIJI_DIR="$HOME/workspace/Fiji"
elif [ -d "/Applications/Fiji.app" ]; then
    FIJI_DIR="/Applications/Fiji.app"
elif [ -d "$HOME/Fiji.app" ]; then
    FIJI_DIR="$HOME/Fiji.app"
else
    echo "ERROR: Cannot find Fiji. Please pass the path as an argument:"
    echo "  ./build.sh /path/to/Fiji"
    exit 1
fi

# --- Locate ij.jar ---
IJ_JAR=$(find "$FIJI_DIR" -name "ij-*.jar" -o -name "ij.jar" 2>/dev/null | head -1)
if [ -z "$IJ_JAR" ]; then
    echo "ERROR: Cannot find ij.jar inside $FIJI_DIR"
    echo "Make sure Fiji is properly installed."
    exit 1
fi
echo "Using ImageJ JAR: $IJ_JAR"

# --- Locate Java (prefer Fiji's bundled JDK, fall back to system) ---
FIJI_JAVAC=$(find "$FIJI_DIR/java" -name "javac" 2>/dev/null | head -1)
if [ -n "$FIJI_JAVAC" ]; then
    JAVAC="$FIJI_JAVAC"
    JAR_CMD="$(dirname "$FIJI_JAVAC")/jar"
    echo "Using Fiji's bundled JDK: $JAVAC"
elif command -v javac &>/dev/null; then
    JAVAC="javac"
    JAR_CMD="jar"
    echo "Using system JDK: $(which javac)"
else
    echo "ERROR: No Java compiler found. Install a JDK or use Fiji's bundled Java."
    exit 1
fi

# --- Compile ---
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR"

echo "Compiling..."
"$JAVAC" -cp "$IJ_JAR" -d "$BUILD_DIR" "$SRC_DIR"/Smart_Segmentation.java

# --- Copy plugins.config into the jar ---
cp "$SCRIPT_DIR/plugins.config" "$BUILD_DIR/"

# --- Package JAR ---
echo "Packaging $JAR_NAME..."
cd "$BUILD_DIR"
"$JAR_CMD" cf "$SCRIPT_DIR/$JAR_NAME" plugins.config *.class

echo ""
echo "Built: $SCRIPT_DIR/$JAR_NAME"

# --- Install ---
PLUGINS_DIR="$FIJI_DIR/plugins"
if [ -d "$PLUGINS_DIR" ]; then
    cp "$SCRIPT_DIR/$JAR_NAME" "$PLUGINS_DIR/"
    echo "Installed to: $PLUGINS_DIR/$JAR_NAME"
    echo ""
    echo "Restart Fiji, then go to: Plugins > Smart Segmentation"
else
    echo ""
    echo "To install manually, copy the JAR to your Fiji plugins folder:"
    echo "  cp $SCRIPT_DIR/$JAR_NAME /path/to/Fiji.app/plugins/"
fi
