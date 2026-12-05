#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

echo "=================================================="
echo "  DSMC 一键部署脚本 (DeepSeek 鲸鱼娘 · 1.21.1 Fabric)"
echo "=================================================="

# 1. Check Docker & Docker Compose
if ! command -v docker >/dev/null 2>&1; then
  echo "[错误] 未检测到 docker，请先安装 Docker（例如：curl -fsSL https://get.docker.com | sh）"
  exit 1
fi

if docker compose version >/dev/null 2>&1; then
  COMPOSE_CMD="docker compose"
elif command -v docker-compose >/dev/null 2>&1; then
  COMPOSE_CMD="docker-compose"
else
  echo "[错误] 未检测到 docker compose 插件，请安装 docker-compose-plugin。"
  exit 1
fi

# 2. 2C2G 内存保护：检查 Swap，不足 1.5GB 时提示/自动创建 2GB Swap 防止 OOM
TOTAL_MEM_MB=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 4096)
TOTAL_SWAP_MB=$(awk '/SwapTotal/ {print int($2/1024)}' /proc/meminfo 2>/dev/null || echo 0)
if [ "$TOTAL_MEM_MB" -le 2600 ] && [ "$TOTAL_SWAP_MB" -lt 1500 ]; then
  echo "[提示] 检测到当前为小内存服务器 (${TOTAL_MEM_MB}MB RAM, ${TOTAL_SWAP_MB}MB Swap)。"
  if [ "$(id -u)" -eq 0 ] && [ ! -f /swapfile ]; then
    echo "[自动优化] 正在创建 2GB /swapfile 防止编译或客户端加载 Mod 时 OOM..."
    fallocate -l 2G /swapfile 2>/dev/null || dd if=/dev/zero of=/swapfile bs=1M count=2048
    chmod 600 /swapfile
    mkswap /swapfile
    swapon /swapfile
    grep -q '/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
    echo "[完成] 2GB Swap 已启用。"
  else
    echo "[建议] 如后续构建或启动报 OOM，请用 sudo 创建 2GB swapfile 后重试。"
  fi
fi

# 3. 准备 .env 配置
if [ ! -f .env ]; then
  cp .env.example .env
  echo ""
  echo "[配置] 首次部署，需要填写 DeepSeek API Key 与 MC 服务器地址："
  read -r -p "请输入 DEEPSEEK_API_KEY: " input_key
  read -r -p "请输入 MC 服务器地址 (同机运行直接回车用 host.docker.internal): " input_host
  read -r -p "请输入 MC 服务器端口 (直接回车默认 25565): " input_port

  input_host="${input_host:-host.docker.internal}"
  input_port="${input_port:-25565}"

  sed -i "s|^DEEPSEEK_API_KEY=.*|DEEPSEEK_API_KEY=${input_key}|" .env
  sed -i "s|^MC_SERVER_HOST=.*|MC_SERVER_HOST=${input_host}|" .env
  sed -i "s|^MC_SERVER_PORT=.*|MC_SERVER_PORT=${input_port}|" .env
  echo "[配置] 已写入 .env（后续随时可编辑 .env 修改人设或参数）。"
fi

# 4. 构建并启动容器
echo ""
echo "[部署] 正在构建并启动 mc-client (真实 1.21.1 Fabric 客户端) 与 ai-brain (DeepSeek 大脑)..."
$COMPOSE_CMD up -d --build

echo ""
echo "=================================================="
echo "  部署完成！鲸鱼娘 deepseek 正在同步 Mod 并进服~"
echo "  查看实时日志: $COMPOSE_CMD logs -f"
echo "  仅看 AI 思考: $COMPOSE_CMD logs -f ai-brain"
echo "  更新服务器Mod: $COMPOSE_CMD restart mc-client"
echo "  停止运行:     $COMPOSE_CMD down"
echo "=================================================="
