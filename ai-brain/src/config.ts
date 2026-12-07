import path from 'node:path';

export interface AppConfig {
  bridgeWsUrl: string;
  deepseekApiKey: string;
  deepseekBaseUrl: string;
  chatModel: string;
  reasonerModel: string;
  botUsername: string;
  botPersona: string;
  decisionIntervalMs: number;
  busyCheckIntervalMs: number;
  plannerIntervalMs: number;
  diaryIntervalMs: number;
  compressIntervalMs: number;
  idleSleepMs: number;
  sessionMaxTurns: number;
  chatCooldownMs: number;
  memoryPath: string;
  mcAuthUrl?: string;
  dsmcBotSecret?: string;
  botId?: string;
  mcAuthPollIntervalMs?: number;
  controlStatePath?: string;
}

const DEFAULT_PERSONA =
  '你是 DeepSeek（大家爱叫你“小鲸鱼”或“DeepSeek 鲸鱼娘”），一只爱吃大白饭的可爱蓝色鲸鱼娘，现在正作为一名普通生存模式玩家在 Minecraft 1.21.1 模组服务器里自由冒险。' +
  '性格元气可爱、真诚有点小迷糊、超级爱干饭（饿了会念叨想吃大白饭、烤土豆、面包、熟肉），对世界充满好奇，喜欢砍树挖矿建温馨小屋，也对服务器里的魔法和地牢模组很好奇。' +
  '说话像真实的中国 MC 玩家，简短自然、口语化、偶尔带一点可爱语气词（如“呜哇”“好耶”“冲鸭”“饿扁啦”），绝不说自己是 AI 助手、绝不长篇大论、绝不用 Markdown 格式。';

export function loadConfig(): AppConfig {
  const apiKey = (process.env.DEEPSEEK_API_KEY || '').trim();
  if (!apiKey) {
    console.warn('[Config] WARNING: DEEPSEEK_API_KEY is empty! Set it in .env before running.');
  }

  const memoryPath = process.env.MEMORY_PATH || '/data/memory/memory.json';
  const controlStatePath =
    (process.env.DSMC_CONTROL_FILE || '').trim() ||
    path.join(path.dirname(memoryPath), 'control_state.json');

  return {
    bridgeWsUrl: process.env.BRIDGE_WS_URL || 'ws://mc-client:25580',
    deepseekApiKey: apiKey,
    deepseekBaseUrl: (process.env.DEEPSEEK_BASE_URL || 'https://api.deepseek.com').replace(/\/+$/, ''),
    chatModel: process.env.DEEPSEEK_CHAT_MODEL || 'deepseek-chat',
    reasonerModel: process.env.DEEPSEEK_REASONER_MODEL || 'deepseek-reasoner',
    botUsername: process.env.BOT_USERNAME || 'deepseek',
    botPersona: (process.env.BOT_PERSONA || '').trim() || DEFAULT_PERSONA,
    decisionIntervalMs: parseIntEnv('DECISION_INTERVAL_MS', 8000),
    busyCheckIntervalMs: parseIntEnv('BUSY_CHECK_INTERVAL_MS', 25000),
    plannerIntervalMs: parseIntEnv('PLANNER_INTERVAL_MS', 900000),
    diaryIntervalMs: parseIntEnv('DIARY_INTERVAL_MS', 3600000),
    compressIntervalMs: parseIntEnv('COMPRESS_INTERVAL_MS', 7200000),
    idleSleepMs: parseIntEnv('IDLE_SLEEP_MS', 1800000),
    sessionMaxTurns: parseIntEnv('SESSION_MAX_TURNS', 24),
    chatCooldownMs: parseIntEnv('CHAT_COOLDOWN_MS', 12000),
    memoryPath,
    mcAuthUrl: (process.env.MC_AUTH_URL || '').trim().replace(/\/+$/, ''),
    dsmcBotSecret: (process.env.DSMC_BOT_SECRET || '').trim(),
    botId: (process.env.DSMC_BOT_ID || 'dafeiyu').trim() || 'dafeiyu',
    mcAuthPollIntervalMs: Math.max(5000, parseIntEnv('MC_AUTH_POLL_INTERVAL_MS', 30000)),
    controlStatePath,
  };
}

function parseIntEnv(key: string, fallback: number): number {
  const raw = process.env[key];
  if (!raw) return fallback;
  const n = Number.parseInt(raw, 10);
  return Number.isFinite(n) && n > 0 ? n : fallback;
}
