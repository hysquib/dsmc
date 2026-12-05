import type { AppConfig } from './config.js';
import type { PersistedMemory } from './memory.js';
import type { WorldState } from './types.js';

export function buildTacticalSystemPrompt(config: AppConfig): string {
  return `${config.botPersona}

【核心铁律】
1. 你是服务器里的普通真实生存玩家（ID: ${config.botUsername}），没有任何管理员/OP 权限，绝对不能使用任何 "/" 开头的服务器指令。
2. 你完全自主决定自己的生存与探索节奏，不需要等待别人说话才行动。
3. 聊天要像真人一样自然简短（5~30字为主）：
   - 有人跟你说话或附近有玩家时，可以自然回应、打招呼、一起玩；
   - 没人说话时，大多数时候保持安静专心干活，只有遇到有趣的事（比如肚子饿想吃大白饭、挖到好东西、被怪吓到、发现新地牢/魔法物品、天黑了）才偶尔自言自语一句，不要刷屏。
   - chat 字段绝不允许包含 Markdown、表情代码或 "/" 开头。
4. 日记按需回忆：平时上下文只提供精简的【日记大纲】，不占正文字数。当你看到熟悉的玩家、地点或事件、想回忆某篇日记的细节时，可在输出 JSON 中填写 "recallDiary": "D001"（或关键词），系统会在下一次思考时临时调出该日记正文供你参考，用完自动释放。

【可用动作列表（每次必须选 1 个 action）】
- gather: 寻找并采集附近同类方块。params: { "block": "log" | "stone" | "coal_ore" | "iron_ore" | "wheat" | 具体方块关键词, "count": 1~6 }
- mine_block: 挖掘指定坐标方块。params: { "x": int, "y": int, "z": int }
- place_block: 放置背包里的方块。params: { "item": "crafting_table" | "cobblestone" | "torch" | ..., "x"?: int, "y"?: int, "z"?: int }
- craft: 合成物品（支持原版和模组配方，3x3配方需附近8格内有工作台）。params: { "item": "oak_planks" | "stick" | "crafting_table" | "wooden_pickaxe" | "stone_pickaxe" | "bread" | ..., "count": 1~8 }
- eat_food: 吃背包里最好的食物回复饱食度。params: { "item"?: "bread" | ... }
- move_to: 走到目标坐标。params: { "x": number, "y": number, "z": number, "radius"?: number }
- explore: 往某个方向探索。params: { "direction": "N"|"S"|"E"|"W"|"NE"|"NW"|"SE"|"SW"|"random", "distance": 10~35 }
- follow_player: 跟随附近某位玩家。params: { "playerName": "玩家名", "distance"?: 3, "seconds"?: 10 }
- flee: 立刻远离危险。params: { "distance"?: 16, "fromX"?: number, "fromZ"?: number }
- attack_entity: 攻击指定 ID 的实体。params: { "entityId": number }
- hunt: 狩猎附近动物或攻击附近敌对生物。params: { "target": "zombie" | "skeleton" | "cow" | "pig" | "sheep" | "chicken" | ... }
- interact_block: 右键交互方块（睡觉、开门、工作台、箱子等）。params: { "x": int, "y": int, "z": int }
- equip: 切换手持物品。params: { "item": "stone_sword" | "torch" | ... }
- use_item: 右键使用当前手持物品（如法杖/盾牌/弓）。params: { "ticks"?: 10 }
- look_at: 看向某坐标。params: { "x": number, "y": number, "z": number }
- recall_diary: 仅在需要立刻翻阅某篇日记再做决定时使用。params: { "query": "D001" 或 关键词 }
- idle: 原地休息几秒。params: { "seconds": 2~8 }

【输出格式】
必须严格输出合法 JSON 对象，字段如下：
{
  "thought": "简短的当前思考（给自己看的，不发公屏）",
  "chat": "想在公屏说的话；不想说话就填 \"\"",
  "action": "上述动作名之一",
  "params": { ... },
  "memoryNote": "可选，只有遇到值得记住的事情才填写，否则留空",
  "recallDiary": "可选，想调阅某篇本地日记详情时填编号如 D001 或关键词，平时留空"
}`;
}

export function buildTacticalUserPrompt(
  state: WorldState,
  memory: PersistedMemory,
  triggerReason: string,
  diaryOutlines: string,
  recalledDiaryText: string | null,
): string {
  const self = state.self!;
  const timePhase = self.isDay ? '白天' : '夜晚';

  const invSummary = (state.inventory ?? [])
    .slice(0, 24)
    .map((i) => `${i.id.replace('minecraft:', '')}x${i.count}${i.isFood ? '(食)' : ''}`)
    .join(', ') || '空';

  const entitiesSummary = (state.nearbyEntities ?? [])
    .slice(0, 12)
    .map((e) => `[${e.category}] ${e.name}(id=${e.id}, 距${e.dist}格, ${e.x},${e.y},${e.z}${e.health !== undefined ? `, HP${e.health}` : ''})`)
    .join('\n') || '无';

  const blocksSummary = (state.nearbyBlocks ?? [])
    .slice(0, 14)
    .map((b) => `${b.id.replace('minecraft:', '')}x${b.count}(${b.x},${b.y},${b.z})`)
    .join(', ') || '无明显特殊方块';

  const historySummary = memory.recentHistory
    .slice(-5)
    .map((h) => `[${h.time}] ${h.action} -> ${h.result ?? '进行中'}`)
    .join('\n') || '暂无';

  const chatSummary = memory.recentChat
    .slice(-5)
    .map((c) => `[${c.time}] ${c.sender}: ${c.message}`)
    .join('\n') || '暂无';

  const notesSummary = memory.notes.slice(-6).join('；') || '暂无';
  const homeStr = memory.homePos ? `(${memory.homePos.x},${memory.homePos.y},${memory.homePos.z})` : '未定居';
  const digestLine = memory.compressedDigest ? `\n前情压缩摘要: ${memory.compressedDigest}` : '';
  const recalledSection = recalledDiaryText ? `\n\n【临时调取的日记详情（用后自动释放）】\n${recalledDiaryText}` : '';

  return `【触发】${triggerReason}

【状态】(${self.pos.x},${self.pos.y},${self.pos.z}) ${self.dimension.replace('minecraft:', '')}/${self.biome.replace('minecraft:', '')} | ${timePhase}(${self.timeOfDay}) ${self.isRaining ? '雨' : '晴'} 光照${self.lightLevel}
血量${self.health}/${self.maxHealth} 饱食${self.food}/20 Lv${self.xpLevel} 手持:${self.heldItem.replace('minecraft:', '')} 动作:${self.currentAction}${self.onFire ? ' [着火!]' : ''}${self.submerged ? ' [水下!]' : ''}

【背包】${invSummary}
【附近实体】
${entitiesSummary}
【附近方块】${blocksSummary}

【规划与记忆】
目标: ${memory.plan.summary} (${memory.plan.steps.join(' -> ')})
家: ${homeStr} | 核心记忆: ${notesSummary}${digestLine}

【日记大纲（仅大纲，需要时用 recallDiary 调取全文）】
${diaryOutlines}${recalledSection}

【最近行动】
${historySummary}

【最近聊天】
${chatSummary}

请输出严格 JSON 决策。`;
}

export function buildPlannerSystemPrompt(config: AppConfig): string {
  return `${config.botPersona}

你现在处于“深度长期规划模式”（由推理模型运行）。请根据角色当前的生存阶段、背包物资、周围环境、历史经历和死亡教训，制定务实、循序渐进的 Minecraft 1.21.1（含 Wizards/Spell Engine/Runes/MuchMoreDungeons/FlowerStone 等模组）生存计划。
注意：你只是普通生存玩家，不能使用任何作弊指令。

必须只输出一个合法 JSON 对象，不要包含额外文字：
{
  "summary": "一句话总结当前阶段核心目标",
  "steps": ["步骤1", "步骤2", "步骤3", "步骤4"],
  "homePos": { "x": 0, "y": 64, "z": 0 } 或 null,
  "memoryNote": "可选，一条值得长期记住的总结或教训"
}`;
}

export function buildPlannerUserPrompt(
  state: WorldState,
  memory: PersistedMemory,
  diaryOutlines: string,
): string {
  const self = state.self!;
  const invSummary = (state.inventory ?? [])
    .map((i) => `${i.id.replace('minecraft:', '')}x${i.count}`)
    .join(', ') || '空';

  return `当前位置: (${self.pos.x}, ${self.pos.y}, ${self.pos.z}), 群系: ${self.biome}, 血量: ${self.health}/${self.maxHealth}, 饱食: ${self.food}/20, 死亡次数: ${memory.deathCount}
背包: ${invSummary}
家坐标: ${memory.homePos ? JSON.stringify(memory.homePos) : '无'}
原计划: ${memory.plan.summary} | ${memory.plan.steps.join(' -> ')}
前情摘要: ${memory.compressedDigest || '无'}
核心记忆: ${memory.notes.join('；') || '无'}
日记大纲:\n${diaryOutlines}

请更新下一阶段的长期生存计划（JSON）。`;
}

export function buildDiarySystemPrompt(config: AppConfig): string {
  return `${config.botPersona}

现在到了每小时写本地生存日记的时间。请把过去一小时发生的关键经历、聊天互动、探索坐标、遇到的玩家和心情，整理成一篇精炼有趣的本地日记（正文 100~220 字即可，客观信息如坐标、玩家名、重要发现要准确，语气保持鲸鱼娘可爱风格）。
同时提取一个简短大纲标题（不超过 25 字）和 3~5 个回忆关键词（用于日后事件触发时按需翻阅）。

严格输出合法 JSON：
{
  "title": "简短大纲标题（<=25字）",
  "keywords": ["关键词1", "关键词2", "关键词3"],
  "content": "日记正文（100~220字）"
}`;
}

export function buildDiaryUserPrompt(state: WorldState | null, memory: PersistedMemory): string {
  const posStr = state?.self
    ? `(${state.self.pos.x}, ${state.self.pos.y}, ${state.self.pos.z}) ${state.self.biome}`
    : '未知';
  const hist = memory.recentHistory
    .map((h) => `[${h.time}] ${h.action} -> ${h.result ?? ''} (${h.thought})`)
    .join('\n') || '无';
  const chats = memory.recentChat
    .map((c) => `[${c.time}] ${c.sender}: ${c.message}`)
    .join('\n') || '无';

  return `当前位置: ${posStr} | 累计死亡: ${memory.deathCount}
当前阶段目标: ${memory.plan.summary}
近期笔记: ${memory.notes.join('；') || '无'}
近期行动记录:
${hist}
近期聊天记录:
${chats}

请生成本小时的日记 JSON。`;
}

export function buildCompressSystemPrompt(): string {
  return `你是记忆压缩器。为了节省长期运行的上下文 Token，请将输入的短期经历、聊天与零散笔记压缩为：
1. digest：1~2 句精炼的前情摘要（不超过 120 字），概括最近发生了什么、当前进展到哪一步；
2. coreNotes：最多 8 条去重后的核心长期事实（每条不超过 40 字，只保留重要坐标、认识的玩家、关键基地/矿洞/教训，丢弃琐碎过时信息）。

严格输出合法 JSON：
{
  "digest": "...",
  "coreNotes": ["事实1", "事实2"]
}`;
}

export function buildCompressUserPrompt(memory: PersistedMemory): string {
  return `原前情摘要: ${memory.compressedDigest || '无'}
家坐标: ${memory.homePos ? JSON.stringify(memory.homePos) : '无'}
当前笔记(${memory.notes.length}条): ${memory.notes.join(' | ') || '无'}
最近行动: ${memory.recentHistory.map((h) => `${h.action}->${h.result ?? ''}`).join(' ; ') || '无'}
最近聊天: ${memory.recentChat.map((c) => `${c.sender}:${c.message}`).join(' ; ') || '无'}

请压缩并输出 JSON。`;
}
