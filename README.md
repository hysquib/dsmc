# DSMC · DeepSeek 鲸鱼娘自主生存 Minecraft 1.21.1 Fabric 客户端

一个面向 **Minecraft 1.21.1 Fabric 模组服务器** 的自主 AI 玩家项目：在 Linux 服务器上通过 **Docker Compose 一键部署**，运行真正的 **1.21.1 Fabric 无头客户端**，以普通离线真实玩家（`deepseek`）身份加入你的服务器，由 **DeepSeek 混合模型（`deepseek-chat` + `deepseek-reasoner`）** 自主决定生存、探索、采集、合成、战斗与自然聊天。

## 核心特点

- **100% 真实玩家，非假人、无 OP 接口**：
  - 在容器内以 `Xvfb` + 软件渲染运行真实的 Minecraft 1.21.1 Fabric 客户端，**无需在你的 MC 服务器端安装任何额外 Mod**。
  - 纯客户端桥接 Mod（`dsmc-bridge`）只执行普通玩家级操作（真实移动跳跃、真实挖掘耗时、真实攻击冷却、吃食物、2x2/3x3 真实合成、右键交互、公屏聊天），**代码层严禁发送任何 `/` 开头的服务器指令**。
- **自动同步 + 断线重连自动对齐 `mods.hysquib.cn` 全部模组**：
  - 由 `mc-client/auto_align_mods.py` 托管启动与重连监听：启动时自动校验 SHA-256 与 `fabric.mod.json` ID 同步全部 Mod；运行期间一旦发生断线/重连或 Mod 不匹配被踢，会自动对比远端 `manifest.json`——已对齐则直接快速重连，未对齐则先安全预下载校验、再自动重启客户端加载新 Mod 并重新进服（全程保护 `dsmc-bridge.jar`）。
- **真正自主生存（无需玩家聊天触发）**：
  - **本能反射层（0 Token）**：残血遇怪自动逃跑、饥饿自动干饭。
  - **战术决策层（`deepseek-chat`）**：持续自主循环，决定砍树、挖矿、合成、打怪、建家、探索并自然参与聊天。
  - **长期规划层（`deepseek-reasoner`）**：定期结合持久化记忆复盘并更新中长期生存计划。
  - **省 Token 日记与压缩机制**：每隔 **1 小时**自动把经历总结成 Markdown 日记存到本地（`/data/memory/diaries/`），平时只在上下文里放极简大纲（不占正文 Token），回忆起相关事件/玩家时再按需临时调阅并自动释放；每隔 **2 小时**自动压缩短期对话与笔记，让长期运行的 Token 消耗与响应速度始终保持稳定。
- **内置可爱鲸鱼娘人设**：
  - 默认 ID 为 `deepseek`，内置“爱吃大白饭的可爱蓝色鲸鱼娘”性格，自然口语化聊天，不刷屏、不说 AI 套话。
- **专为 2核2G 广州 Linux 服务器优化**：
  - 内置 BMCLAPI 国内镜像加速、低画质/低帧率/320x240 极简无头配置、JVM 内存调优与 2GB Swap 自动保护。

## 广州服务器一键部署

```bash
git clone https://github.com/hysquib/dsmc.git
cd dsmc
chmod +x deploy.sh
./deploy.sh
```

首次运行会交互式提示你填写：
1. `DEEPSEEK_API_KEY`
2. `MC_SERVER_HOST`（如果 MC 服务器就在同一台广州机器上，直接回车使用 `host.docker.internal`）
3. `MC_SERVER_PORT`（默认 `25565`）

> 也可以提前 `cp .env.example .env` 手动编辑好配置，再直接运行 `docker compose up -d --build`。

## 常用运维命令

```bash
# 查看所有日志
docker compose logs -f

# 只看鲸鱼娘的思考、行动与聊天
docker compose logs -f ai-brain

# 服务器在 mods.hysquib.cn 更新了 Mod 后，重启客户端即可自动同步
docker compose restart mc-client

# 停止并清理容器（游戏缓存与 AI 记忆会保留在 Docker Volume 中）
docker compose down
```

## 目录结构

- `mod/`：纯客户端 Fabric 1.21.1 桥接模组（`dsmc-bridge`）
- `mc-client/`：无头真实 1.21.1 Fabric 客户端 Docker 镜像、BMCLAPI 启动器与 `mods.hysquib.cn` 自动同步脚本
- `ai-brain/`：Node.js + TypeScript DeepSeek 三层自主生存大脑与持久化记忆模块
- `docker-compose.yml` & `deploy.sh`：一键部署编排与 2C2G 优化脚本