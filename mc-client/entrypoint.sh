#!/usr/bin/env bash
set -euo pipefail

export MC_GAME_DIR="${MC_GAME_DIR:-/data/mc}"
export MODS_DIR="${MODS_DIR:-${MC_GAME_DIR}/mods}"
export DSMC_BRIDGE_SRC="/opt/dsmc/dsmc-bridge.jar"
mkdir -p "${MODS_DIR}"

# 1. Install our client-side Fabric AI bridge mod
rm -f "${MODS_DIR}/dsmc-bridge-"*.jar
cp -f "${DSMC_BRIDGE_SRC}" "${MODS_DIR}/dsmc-bridge.jar"

# 2. Launch headless Xvfb + Mesa software OpenGL + real Fabric 1.21.1 client
#    supervised by auto_align_mods.py (syncs on start + auto-aligns mods on disconnect/reconnect)
export LIBGL_ALWAYS_SOFTWARE=1
export MESA_GL_VERSION_OVERRIDE=3.3
export MESA_GLSL_VERSION_OVERRIDE=330
export GALLIUM_DRIVER=llvmpipe
export LP_NUM_THREADS=1
export ALSOFT_DRIVERS=null

exec python3 /opt/dsmc/auto_align_mods.py wrap --sync-on-start -- \
  xvfb-run -a -s "-screen 0 320x240x24" python3 /opt/dsmc/launch_mc.py
