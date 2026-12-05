#!/usr/bin/env bash
set -euo pipefail

export MC_GAME_DIR="${MC_GAME_DIR:-/data/mc}"
mkdir -p "${MC_GAME_DIR}/mods"

# 1. Install our client-side Fabric AI bridge mod
rm -f "${MC_GAME_DIR}/mods/dsmc-bridge-"*.jar
cp /opt/dsmc/dsmc-bridge.jar "${MC_GAME_DIR}/mods/dsmc-bridge.jar"

# 2. Sync server mods from mods.hysquib.cn/mods/manifest.json
python3 /opt/dsmc/sync_mods.py

# 3. Launch headless Xvfb + Mesa software OpenGL + real Fabric 1.21.1 client
export LIBGL_ALWAYS_SOFTWARE=1
export MESA_GL_VERSION_OVERRIDE=3.3
export MESA_GLSL_VERSION_OVERRIDE=330
export GALLIUM_DRIVER=llvmpipe
export LP_NUM_THREADS=1
export ALSOFT_DRIVERS=null

exec xvfb-run -a -s "-screen 0 320x240x24" python3 /opt/dsmc/launch_mc.py
