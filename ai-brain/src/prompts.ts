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
- idle: 原地休息几秒。params: { "seconds": 2~8 }

【输出格式】
必须严格输出合法 JSON 对象，字段如下：
{
  "thought": "简短的当前思考（给自己看的，不发公屏）",
  "chat": "想在公屏说的话；不想说话就填 \"\"",
  "action": "上述动作名之一",
  "params": { ... },
  "memoryNote": "可选，只有遇到值得长期记住的事情（如发现村庄/地牢/矿洞/交到朋友/定了家坐标）才填写，否则留空"
}`;
}

export function buildTacticalUserPrompt(
  state: WorldState,
  memory: PersistedMemory,
  triggerReason: string,
): string {
  const self = state.self!;
  const timePhase = self.isDay ? '白天' : '夜晚';

  const invSummary = (state.inventory ?? [])
    .map((i) => `${i.id.replace('minecraft:', '')}x${i.count}${i.isFood ? '(食物)' : ''}`)
    .join(', ') || '空';

  const entitiesSummary = (state.nearbyEntities ?? [])
    .slice(0, 15)
    .map((e) => `[${e.category}] ${e.name}(id=${e.id}, ${e.type.replace('minecraft:', '')}, 距${e.dist}格, 坐标${e.x},${e.y},${e.z}${e.health !== undefined ? `, HP${e.health}` : ''})`)
    .join('\n') || '无';

  const blocksSummary = (state.nearbyBlocks ?? [])
    .slice(0, 18)
    .map((b) => `${b.id.replace('minecraft:', '')}x${b.count}(最近:${b.x},${b.y},${b.z} 距${b.dist}格)`)
    .join(', ') || '无明显特殊方块';

  const historySummary = memory.recentHistory
    .slice(-6)
    .map((h) => `[${h.time}] ${h.action} -> ${h.result ?? '进行中'} (${h.thought})`)
    .join('\n') || '暂无';

  const chatSummary = memory.recentChat
    .slice(-6)
    .map((c) => `[${c.time}] ${c.sender}: ${c.message}`)
    .join('\n') || '暂无';

  const notesSummary = memory.notes.slice(-8).join('；') || '暂无';
  const homeStr = memory.homePos ? `(${memory.homePos.x}, ${memory.homePos.y}, ${memory.homePos.z})` : '暂未定居';

  return `【触发原因】${triggerReason}

【当前自身状态】
位置: (${self.pos.x}, ${self.pos.y}, ${self.pos.z}) | 维度: ${self.dimension.replace('minecraft:', '')} | 群系: ${self.biome.replace('minecraft:', '')}
时间: ${timePhase}(${self.timeOfDay}/24000) | 天气: ${self.isRaining ? '下雨' : '晴'} | 光照: ${self.lightLevel}
血量: ${self.health}/${self.maxHealth} | 饱食度: ${self.food}/20 | 等级: ${self.xpLevel} | 手持: ${self.heldItem.replace('minecraft:', '')}
异常状态: ${self.onFire ? '着火! ' : ''}${self.submerged ? '水下! ' : ''}${self.effects.map((e) => e.id).join(',') || '无'}
当前动作: ${self.currentAction}

【背包】
${invSummary}

【附近实体】
${entitiesSummary}

【附近方块(12格内)】
${blocksSummary}

【长期生存规划】
总体目标: ${memory.plan.summary}
步骤: ${memory.plan.steps.join(' -> ')}
家坐标: ${homeStr}
长期记忆: ${notesSummary}

【最近行动】
${historySummary}

【最近聊天】
${chatSummary}

请决定下一步行动，严格输出 JSON。`;
}

export function buildPlannerSystemPrompt(config: AppConfig): string {
  return `${config.botPersona}

你现在处于“深度长期规划模式”（由推理模型运行）。请根据角色当前的生存阶段、背包物资、周围环境、历史经历和死亡教训，制定务实、循序渐进的 Minecraft 1.21.1（含 Wizards/Spell Engine/Runes/MuchMoreDungeons 等模组）生存计划。
注意：你只是普通生存玩家，不能使用任何作弊指令。

必须只输出一个合法 JSON 对象，不要包含额外文字：
{
  "summary": "一句话总结当前阶段核心目标（如：集齐铁套和充足食物后去探索附近地牢）",
  "steps": ["步骤1", "步骤2", "步骤3", "步骤4"],
  "homePos": { "x": 0, "y": 64, "z": 0 } 或 null（如果已有明确基地坐标就保留或更新，没有则填 null）,
  "memoryNote": "可选，一条值得长期记住的总结或教训"
}`;
}

export function buildPlannerUserPrompt(state: WorldState, memory: PersistedMemory): string {
  const self = state.self!;
  const invSummary = (state.inventory ?? [])
    .map((i) => `${i.id.replace('minecraft:', '')}x${i.count}`)
    .join(', ') || '空';

  return `当前位置: (${self.pos.x}, ${self.pos.y}, ${self.pos.z}), 群系: ${self.biome}, 血量: ${self.health}/${self.maxHealth}, 饱食: ${self.food}/20, 死亡次数: ${memory.deathCount}
背包: ${invSummary}
家坐标: ${memory.homePos ? JSON.stringify(memory.homePos) : '无'}
原计划: ${memory.plan.summary} | ${memory.plan.steps.join(' -> ')}
长期记忆: ${memory.notes.join('；') || '无'}
最近经历: ${memory.recentHistory.slice(-10).map((h) => `${h.action}:${h.result ?? ''}`).join(' | ') || '无'}

请更新下一阶段的长期生存计划（JSON）。`;
}
