import type { AppConfig } from './config.js';
import type { Landmark, PersistedMemory } from './memory.js';
import type { ActiveGoal, WorldState } from './types.js';

export function compassFromDelta(dx: number, dz: number): string {
  if (Math.abs(dx) < 0.01 && Math.abs(dz) < 0.01) return '原地';
  const deg = (Math.atan2(dz, dx) * 180) / Math.PI;
  if (deg >= -22.5 && deg < 22.5) return '东E';
  if (deg >= 22.5 && deg < 67.5) return '东南SE';
  if (deg >= 67.5 && deg < 112.5) return '南S';
  if (deg >= 112.5 && deg < 157.5) return '西南SW';
  if (deg >= 157.5 || deg < -157.5) return '西W';
  if (deg >= -157.5 && deg < -112.5) return '西北NW';
  if (deg >= -112.5 && deg < -67.5) return '北N';
  return '东北NE';
}

/**
 * 100% STATIC system prompt (never changes across turns -> always hits DeepSeek KV Prefix Cache).
 */
export function buildTacticalSystemPrompt(config: AppConfig): string {
  return `${config.botPersona}

【核心铁律】
1. 你是服务器里的普通真实生存玩家（ID: ${config.botUsername}），没有任何管理员/OP 权限，绝对不能使用任何 "/" 开头的服务器指令。
2. 你完全自主决定自己的生存与探索节奏，不需要等待别人说话才行动。
3. 聊天要像真人一样自然简短（5~30字为主）：
   - 有人跟你说话或附近有玩家时，可以自然回应、打招呼、一起玩；
   - 没人说话时，大多数时候保持安静专心干活，只有遇到有趣的事（比如肚子饿想吃大白饭、挖到好东西、被怪吓到、发现新地牢/魔法物品、天黑了）才偶尔自言自语一句，不要刷屏。
   - chat 字段绝不允许包含 Markdown、表情代码或 "/" 开头。
4. 目标管理（Goal，防止忘记自己要干啥）：
   - 始终专注推进当前的【当前目标】；如果玩家委托了任务或你自己决定做一件事，请用 "goalUpdate": {"status":"set","title":"...","source":"player"|"self","progress":"..."} 记下来；
   - 推进过程中可用 "status":"progress" 更新进度；
   - 完成后务必发 "status":"done"，系统会自动让你回归自由自主生存。
5. 日记按需回忆：平时上下文只提供精简的【日记大纲】，不占正文字数。回忆起相关事件/玩家/地点时，可填 "recallDiary": "D001"（或关键词），系统会临时调出正文供你参考，用完自动释放。
6. 可观测验收与跳步原则（参考 AltoClef / Voyager）：
   - 每次严格根据【真实背包与附近方块】推导下一步：如果包里已经有成品或玩家中途送了材料，直接跳步，绝不重复采集已有材料；
   - 只有背包或世界状态里真的出现目标成品/数量达标时，才可标记 goalUpdate.status = "done"；
   - 血量>15 且饱食>15 即为健康状态，专注推进具体可验证的小目标（如“合成石镐”“挖6个煤”“激活花柠魔法石”），不要空想大而空的建筑任务；
   - 若提示保护区或 SPAWN_PROTECTED（出生点/领地无法破坏或放置方块），必须先用 explore {"direction":"AWAY_SPAWN","distance":30} 离开保护区再采集或放方块；存取箱子请用 take_items / store_items。
7. 空间方向与昼夜感知：坐标方向固定为 北N(-Z)、南S(+Z)、东E(+X)、西W(-X)。状态里的「朝」是你面朝方向，「视」是准星正前方的方块/实体，「周」是周围8个方向的地形（墙堵/深坑/水域/平畅，卡住时往平畅方向走），「远地标」是你记住的工作台/箱子/床/魔法石位置。看到「傍晚快天黑」或「入夜(可睡觉)」要及时回基地/找床睡觉或进屋点亮火把，地下/黑夜注意光亮防刷怪。

【行为对照示例（必须严格遵守）】
- 玩家说「我去矿洞了」（告知去向，未叫你跟随）→ chat:"注意安全呀！挖到好东西给小鲸鱼看看~", action:"keep_current"（不打断自己当前的活）
- 玩家说「deepseek 跟我去矿洞」（明确邀请）→ chat:"好耶冲鸭！我跟在你后面~", action:"follow_player", params:{"playerName":"玩家名","seconds":15}, goalUpdate:{"status":"set","title":"跟玩家去矿洞","source":"player","progress":"跟随中"}
- 正在 gather 砍树时玩家问「你在干嘛」→ chat:"在砍木头准备做工具呢~", action:"keep_current"
- 玩家扔给你 3 个圆石且包里已有木棍、身旁有工作台 → 直接 craft 合成 stone_pickaxe，跳过挖石头

【可用动作列表（每次必须选 1 个 action）】
- gather: 寻找并采集附近同类方块。params: { "block": "log" | "stone" | "coal_ore" | "iron_ore" | "wheat" | 具体方块关键词, "count": 1~6 }
- mine_block: 挖掘指定坐标方块。params: { "x": int, "y": int, "z": int }
- place_block: 放置背包里的方块。params: { "item": "crafting_table" | "cobblestone" | "torch" | ..., "x"?: int, "y"?: int, "z"?: int }
- craft: 合成物品（支持原版和模组配方，3x3配方需附近20格内有工作台）。params: { "item": "oak_planks" | "stick" | "crafting_table" | "wooden_pickaxe" | "stone_pickaxe" | "bread" | ..., "count": 1~8 }
- smelt: 使用附近熔炉/烟熏炉烧炼或取出成品（烤肉/烧铁矿/烧木炭）。params: { "input"?: "raw_iron" | "raw_beef" | "potato" | ..., "fuel"?: "coal" | "planks" | ... }
- eat_food: 吃背包里最好的食物回复饱食度。params: { "item"?: "bread" | ... }
- sleep_in_bed: 寻找附近床睡觉跳过夜晚并设重生点。params: {}
- equip_armor: 自动穿戴背包里更好的护甲（含模组护甲/法袍）。params: {}
- store_items: 把物品存进附近箱子/木桶。params: { "item"?: "cobblestone" | ... }
- take_items: 从附近箱子/木桶取物品。params: { "item"?: "iron" | "bread" | ... }
- drop_item: 丢弃背包物品或扔东西送给玩家。params: { "item": "bread" | ..., "all"?: false }
- pickup_items: 主动走过去捡起周围地面掉落物。params: {}
- move_to: 走到目标坐标。params: { "x": number, "y": number, "z": number, "radius"?: number }
- explore: 往某个方向探索。params: { "direction": "AWAY_SPAWN"|"N"|"S"|"E"|"W"|"NE"|"NW"|"SE"|"SW"|"random", "distance": 10~35 }
- follow_player: 跟随附近某位玩家。params: { "playerName": "玩家名", "distance"?: 3, "seconds"?: 10 }
- flee: 立刻远离危险。params: { "distance"?: 16, "fromX"?: number, "fromZ"?: number }
- jump: 原地跳1~3下（打招呼/卡住脱困）。params: { "times"?: 1~3 }
- pillar_up: 脚下垫方块向上爬（掉进坑/矿洞时脱困）。params: { "count"?: 1~6 }
- attack_entity: 攻击指定 ID 的实体。params: { "entityId": number }
- hunt: 狩猎附近动物或攻击附近敌对生物。params: { "target": "zombie" | "skeleton" | "cow" | "pig" | "sheep" | "chicken" | ... }
- interact_block: 右键交互方块（开门、拉杆、按钮、魔法石等）。params: { "x": int, "y": int, "z": int }
- equip: 切换手持物品。params: { "item": "stone_sword" | "torch" | ... }
- use_item: 右键使用当前手持物品（如法杖/盾牌/弓）。params: { "ticks"?: 10 }
- look_at: 看向某坐标。params: { "x": number, "y": number, "z": number }
- recall_diary: 仅在需要立刻翻阅某篇日记再做决定时使用。params: { "query": "D001" 或 关键词 }
- 花柠魔法石(FlowerStone)动作（仅正常玩家发包，无作弊）：
  - fs_travel: 站在魔法石8格内传送到指定传送点。params: { "target": "传送点名称或UUID" }
  - fs_rename_stone / fs_share_stone: 给附近8格内自己的魔法石改名或开关共享。params: { "name": "...", "icon"?: "✦" } / { "shared": true|false }
  - fs_accept_tp / fs_deny_tp: 同意或拒绝收到的玩家互传请求。params: { "token"?: "..." }
  - fs_goto_player / fs_invite_player: 向在线玩家发起「去找TA」或「邀请过来」互传请求。params: { "player": "玩家名" }
  - fs_back: 花柠星图「返回上次位置」。params: {}
  - fs_add_marker / fs_remove_marker: 在当前位置添加或删除星图标记。params: { "name": "...", "shared"?: false } / { "target": "标记名" }
  - fs_nav_death: 开启指向最近死亡点的导航。params: {}
- keep_current: 保持当前正在执行的动作不打断（例如一边砍树/赶路一边回玩家一句聊天）。params: {}
- idle: 原地休息几秒。params: { "seconds": 2~8 }

【输出格式】
必须严格输出合法 JSON 对象：
{
  "thought": "简短思考（不发公屏）",
  "chat": "公屏说话；不想说填 \"\"",
  "action": "动作名",
  "params": { ... },
  "goalUpdate": { "status": "set"|"progress"|"done", "title"?: "...", "source"?: "player"|"self", "progress"?: "..." },
  "memoryNote": "可选，值得记住的事实",
  "recallDiary": "可选，需调阅的日记编号或关键词"
}`;
}

/**
 * Stable session anchor (placed once at the start of a multi-turn session so it stays 100% KV-cached
 * across all subsequent turns in the session!).
 */
export function buildSessionAnchorPrompt(memory: PersistedMemory, diaryOutlines: string): string {
  const homeStr = memory.homePos ? `(${memory.homePos.x},${memory.homePos.y},${memory.homePos.z})` : '未定居';
  const landmarksStr = (memory.landmarks ?? []).slice(0, 8)
    .map((l) => `${l.label}(${l.x},${l.y},${l.z})`)
    .join('、') || '暂无';
  const notesSummary = memory.notes.slice(-8).join('；') || '暂无';
  const digestLine = memory.compressedDigest ? `\n前情摘要: ${memory.compressedDigest}` : '';
  const goalLine = memory.currentGoal
    ? `${memory.currentGoal.title} [${memory.currentGoal.source === 'player' ? '玩家委托' : '自主目标'}] 进度: ${memory.currentGoal.progress}`
    : '无（自由自主生存中）';

  return `【本轮会话背景（固定锚点）】
当前目标(Goal): ${goalLine}
长期规划: ${memory.plan.summary} (${memory.plan.steps.join(' -> ')})
家坐标: ${homeStr} | 已知地标: ${landmarksStr}
核心记忆: ${notesSummary}${digestLine}

【本地日记大纲（仅大纲，需要回忆时用 recallDiary 调取全文）】
${diaryOutlines}

接下来每次我会只发给你精简的实时增量状态，请持续连贯地推进目标或自主生存，严格输出 JSON。`;
}

export interface SnapshotBaseline {
  x: number;
  y: number;
  z: number;
  biome: string;
  facing: string;
  isDay: boolean;
  dayPhase: string;
  envLocation: string;
  isRaining: boolean;
  health: number;
  food: number;
  heldItem: string;
  invCounts: Record<string, number>;
  goalText: string;
  blockSig: string;
  lastBlockScanPos: { x: number; y: number; z: number };
  lastSurroundingsPos: { x: number; y: number; z: number };
}

export function extractSnapshotBaseline(state: WorldState, currentGoal: ActiveGoal | null): SnapshotBaseline {
  const self = state.self!;
  const invCounts: Record<string, number> = {};
  for (const i of state.inventory ?? []) {
    const key = i.id.replace('minecraft:', '');
    invCounts[key] = (invCounts[key] ?? 0) + i.count;
  }
  const rad = ((self.yaw ?? 0) * Math.PI) / 180;
  const facing = self.facing ?? compassFromDelta(-Math.sin(rad), Math.cos(rad));
  const x = Math.round(self.pos.x);
  const y = Math.round(self.pos.y);
  const z = Math.round(self.pos.z);
  const blockSig = (state.nearbyBlocks ?? [])
    .slice(0, 8)
    .map((b) => `${b.id.replace('minecraft:', '')}@${b.x},${b.y},${b.z}`)
    .join('|');

  return {
    x,
    y,
    z,
    biome: self.biome.replace('minecraft:', ''),
    facing,
    isDay: self.isDay,
    dayPhase: self.dayPhase ?? (self.isDay ? '白天' : '夜晚'),
    envLocation: self.envLocation ?? '露天',
    isRaining: self.isRaining,
    health: self.health,
    food: self.food,
    heldItem: self.heldItem.replace('minecraft:', ''),
    invCounts,
    goalText: currentGoal ? `${currentGoal.title}(${currentGoal.progress})` : '无',
    blockSig,
    lastBlockScanPos: { x, y, z },
    lastSurroundingsPos: { x, y, z },
  };
}

/**
 * AltoClef/Voyager-style state-driven next-step hint derived strictly from real inventory, nearby blocks, and landmarks.
 * Skips steps automatically if the player already owns a tool or was gifted materials mid-way!
 */
export function deriveSurvivalHint(state: WorldState, landmarks: Landmark[] = []): string | null {
  if (state.self?.spawnProtected) {
    return '当前在出生点保护区无法挖掘/放置方块，请立即 explore {"direction":"AWAY_SPAWN","distance":30} 走出保护区';
  }
  const counts: Record<string, number> = {};
  let hasWoodPick = false;
  let hasStoneOrBetterPick = false;
  let hasLog = 0;
  let hasPlanks = 0;
  let hasSticks = 0;
  let hasCobble = 0;
  let hasCraftingTableInInv = false;
  let hasRawIron = 0;

  for (const item of state.inventory ?? []) {
    const id = item.id.replace('minecraft:', '');
    counts[id] = (counts[id] ?? 0) + item.count;
    if (id === 'wooden_pickaxe') hasWoodPick = true;
    if (id === 'stone_pickaxe' || id === 'iron_pickaxe' || id === 'diamond_pickaxe' || id === 'netherite_pickaxe') {
      hasStoneOrBetterPick = true;
    }
    if (id.endsWith('_log') || id.endsWith('_wood')) hasLog += item.count;
    if (id.endsWith('_planks')) hasPlanks += item.count;
    if (id === 'stick') hasSticks += item.count;
    if (id === 'cobblestone' || id === 'cobbled_deepslate') hasCobble += item.count;
    if (id === 'crafting_table') hasCraftingTableInInv = true;
    if (id === 'raw_iron') hasRawIron += item.count;
  }

  const nearbyBlocks = state.nearbyBlocks ?? [];
  const hasTableNearby = nearbyBlocks.some((b) => b.id.includes('crafting_table') && b.dist <= 20);
  const hasFurnaceNearby = nearbyBlocks.some((b) => (b.id.includes('furnace') || b.id.includes('smoker')) && b.dist <= 20);
  const dim = state.self?.dimension || 'minecraft:overworld';
  const rememberedTable = (!hasTableNearby && state.self)
    ? landmarks.find(
      (l) =>
        l.kind === 'crafting_table' &&
        l.dimension === dim &&
        Math.hypot(state.self!.pos.x - l.x, state.self!.pos.z - l.z) <= 80,
    )
    : undefined;

  if (!hasStoneOrBetterPick) {
    if (hasCobble >= 3 && hasSticks >= 2 && hasTableNearby) return '已有圆石+木棍+工作台，可直接 craft stone_pickaxe';
    if (hasCobble >= 3 && hasSticks >= 2 && rememberedTable && !hasCraftingTableInInv) {
      return `已有圆石+木棍，可 move_to 回到已知工作台(${rememberedTable.x},${rememberedTable.y},${rememberedTable.z}) 合成 stone_pickaxe`;
    }
    if (hasCobble >= 3 && hasPlanks >= 2 && hasSticks < 2) return '已有圆石和木板，先 craft stick 再合成石镐';
    if (hasCraftingTableInInv && !hasTableNearby) return '包里有工作台，先 place_block crafting_table';
    if (hasWoodPick && hasCobble < 3) return '已有木镐，去 gather stone 凑3个圆石升石镐';
    if (hasPlanks >= 3 && hasSticks >= 2 && hasTableNearby && !hasWoodPick) return '材料齐了，先 craft wooden_pickaxe';
    if (hasPlanks >= 3 && hasSticks >= 2 && rememberedTable && !hasWoodPick && !hasCraftingTableInInv) {
      return `材料齐了，可 move_to 回到已知工作台(${rememberedTable.x},${rememberedTable.y},${rememberedTable.z}) 合成 wooden_pickaxe`;
    }
    if (hasPlanks >= 4 && !hasTableNearby && !hasCraftingTableInInv && !rememberedTable) return '先 craft crafting_table';
    if (hasLog >= 1 && hasPlanks < 4) return '先用原木 craft planks';
    if (hasLog === 0 && hasPlanks === 0 && !hasWoodPick) return '空手开局：先 gather log 砍树';
  } else {
    if (state.self?.canSleep) {
      const hasBedNearby = nearbyBlocks.some((b) => b.id.endsWith('_bed') && b.dist <= 24);
      const hostileVeryClose = (state.nearbyEntities ?? []).some((e) => e.category === 'hostile' && e.dist <= 8);
      if (hasBedNearby && !hostileVeryClose) {
        return '入夜且附近有床，可 sleep_in_bed 睡觉跳过黑夜并设重生点';
      }
    }
    if (hasRawIron > 0 && hasFurnaceNearby) return '附近有熔炉，可 smelt raw_iron 烧铁锭';
  }
  return null;
}

function formatDistantLandmarks(state: WorldState, landmarks: Landmark[]): string | null {
  if (!state.self || landmarks.length === 0) return null;
  const self = state.self;
  const dim = self.dimension || 'minecraft:overworld';
  const distant = landmarks
    .filter((l) => l.dimension === dim)
    .map((l) => {
      const dist = Math.hypot(l.x - self.pos.x, l.y - self.pos.y, l.z - self.pos.z);
      return { lm: l, dist };
    })
    .filter((item) => item.dist > 16 && item.dist <= 250)
    .sort((a, b) => a.dist - b.dist)
    .slice(0, 5);

  if (distant.length === 0) return null;
  return distant
    .map(({ lm, dist }) => {
      const dir = compassFromDelta(lm.x - self.pos.x, lm.z - self.pos.z);
      return `${lm.label}(${dir} ${Math.round(dist)}m@${lm.x},${lm.y},${lm.z})`;
    })
    .join(', ');
}

/**
 * Turn 0 of a new session: sends full compact snapshot.
 * Turn 1..N: sends ONLY changes (inventory diff, movement/HP/food/time/light diff, entities w/ bearings+coords,
 * cumulative block scan & failure refreshes, distant landmarks) so uncached input stays tiny and KV Prefix Cache stays ~90%+!
 */
export function buildTurnDeltaPrompt(
  state: WorldState,
  triggerSummary: string,
  currentGoal: ActiveGoal | null,
  newChatLines: string[],
  recalledDiaryText: string | null,
  prev: SnapshotBaseline | null,
  landmarks: Landmark[] = [],
): { text: string; baseline: SnapshotBaseline } {
  const self = state.self!;
  const curr = extractSnapshotBaseline(state, currentGoal);
  const lines: string[] = [`触发:${triggerSummary}`];

  const formatEntities = (items: NonNullable<WorldState['nearbyEntities']>) =>
    items
      .map((e) => {
        const dir = e.dir ?? compassFromDelta(e.x - self.pos.x, e.z - self.pos.z);
        return `${e.category[0]}:${e.name}(id=${e.id},${dir} ${e.dist}m@${Math.round(e.x)},${Math.round(e.y)},${Math.round(e.z)})`;
      })
      .join(', ');

  const formatBlocks = (items: NonNullable<WorldState['nearbyBlocks']>) =>
    items
      .map((b) => {
        const dir = b.dir ?? compassFromDelta(b.x + 0.5 - self.pos.x, b.z + 0.5 - self.pos.z);
        return `${b.id.replace('minecraft:', '')}x${b.count}(${dir} ${b.dist}m@${b.x},${b.y},${b.z})`;
      })
      .join(', ');

  if (!prev) {
    // Full compact snapshot for Turn 0 of a fresh session
    const invSummary = Object.entries(curr.invCounts)
      .slice(0, 20)
      .map(([k, v]) => `${k}x${v}`)
      .join(',') || '空';
    const entitiesSummary = formatEntities((state.nearbyEntities ?? []).slice(0, 8)) || '无';
    const blocksSummary = formatBlocks((state.nearbyBlocks ?? []).slice(0, 10)) || '无';

    lines.push(`目标:${curr.goalText}`);
    const lightTag = `光${self.lightLevel}${self.blockLight !== undefined ? `/火${self.blockLight}` : ''}`;
    lines.push(
      `态:(${curr.x},${curr.y},${curr.z}) ${curr.biome} 朝:${curr.facing}${self.lookingAt ? ` 视:${self.lookingAt}` : ''} ` +
      `时:${curr.dayPhase}(${curr.envLocation},${lightTag}${curr.isRaining ? ',雨' : ''}) ` +
      `HP${curr.health}/${self.maxHealth} 食${curr.food}/20 手:${curr.heldItem} 动:${self.currentAction}` +
      `${self.onFire ? ' 火!' : ''}${self.submerged ? ' 水!' : ''}${self.spawnProtected ? ' [保护区!]' : ''}`,
    );
    if (self.surroundings) {
      lines.push(`周:${self.surroundings}`);
    }
    lines.push(`包:${invSummary}`);
    lines.push(`体:${entitiesSummary}`);
    lines.push(`块:${blocksSummary}`);
    const distantStr = formatDistantLandmarks(state, landmarks);
    if (distantStr) {
      lines.push(`远地标:${distantStr}`);
    }
    const hint = deriveSurvivalHint(state, landmarks);
    if (hint) lines.push(`提示:${hint}`);
  } else {
    // True delta mode with cumulative block/surroundings scan anchors so slow walks NEVER become blind
    const isIssueTrigger =
      triggerSummary.includes('动作failed') ||
      triggerSummary.includes('动作stuck') ||
      triggerSummary.includes('动作timeout') ||
      triggerSummary.includes('脱险') ||
      triggerSummary.includes('复活');

    if (curr.goalText !== prev.goalText) {
      lines.push(`目标:${curr.goalText}`);
    }

    const movedFromPrev = Math.hypot(curr.x - prev.x, curr.z - prev.z) + Math.abs(curr.y - prev.y);
    const movedFromBlockScan =
      Math.hypot(curr.x - prev.lastBlockScanPos.x, curr.z - prev.lastBlockScanPos.z) +
      Math.abs(curr.y - prev.lastBlockScanPos.y);
    const movedFromSurroundings =
      Math.hypot(curr.x - prev.lastSurroundingsPos.x, curr.z - prev.lastSurroundingsPos.z) +
      Math.abs(curr.y - prev.lastSurroundingsPos.y);

    const stateParts: string[] = [];
    if (movedFromPrev >= 2) stateParts.push(`(${curr.x},${curr.y},${curr.z})`);
    if (curr.biome !== prev.biome) stateParts.push(curr.biome);
    if (curr.dayPhase !== prev.dayPhase || curr.isDay !== prev.isDay) stateParts.push(`时:${curr.dayPhase}`);
    if (curr.envLocation !== prev.envLocation) {
      stateParts.push(`环:${curr.envLocation}(光${self.lightLevel})`);
    } else if (self.lightLevel <= 7 && (!curr.isDay || curr.envLocation !== '露天')) {
      stateParts.push(`暗(光${self.lightLevel})`);
    }
    if (movedFromPrev >= 4 || isIssueTrigger) {
      stateParts.push(`朝:${curr.facing}${self.lookingAt ? ` 视:${self.lookingAt}` : ''}`);
    }
    if (curr.isRaining !== prev.isRaining) stateParts.push(curr.isRaining ? '下雨' : '雨停');
    if (curr.health !== prev.health || curr.health <= 12) stateParts.push(`HP${curr.health}`);
    if (curr.food !== prev.food || curr.food <= 14) stateParts.push(`食${curr.food}`);
    if (curr.heldItem !== prev.heldItem) stateParts.push(`手:${curr.heldItem}`);
    if (self.onFire) stateParts.push('着火!');
    if (self.submerged) stateParts.push('水下!');
    if (self.spawnProtected) stateParts.push('[保护区!]');
    if (stateParts.length > 0) {
      lines.push(`态变:${stateParts.join(' ')}`);
    }

    // Inventory diff only
    const invDiffs: string[] = [];
    const allKeys = new Set([...Object.keys(prev.invCounts), ...Object.keys(curr.invCounts)]);
    for (const k of allKeys) {
      const delta = (curr.invCounts[k] ?? 0) - (prev.invCounts[k] ?? 0);
      if (delta > 0) invDiffs.push(`+${k}x${delta}`);
      else if (delta < 0) invDiffs.push(`${k}${delta}`);
    }
    if (invDiffs.length > 0) {
      lines.push(`包变:${invDiffs.slice(0, 12).join(',')}`);
    }
    if (invDiffs.length > 0 || isIssueTrigger || curr.dayPhase !== prev.dayPhase) {
      const hint = deriveSurvivalHint(state, landmarks);
      if (hint) lines.push(`提示:${hint}`);
    }

    // Report players, hostiles, and close items/passive targets with bearings & coordinates
    const importantEntities = (state.nearbyEntities ?? [])
      .filter((e) => e.category === 'player' || e.category === 'hostile' || (e.category === 'item' && e.dist <= 10) || e.dist <= 8)
      .slice(0, 6);
    if (importantEntities.length > 0) {
      lines.push(`体:${formatEntities(importantEntities)}`);
    }

    // Refresh nearby blocks whenever accumulated movement from last block scan >= 6m, block layout changed, or action had issues
    if (movedFromBlockScan >= 6 || curr.blockSig !== prev.blockSig || isIssueTrigger) {
      const blocksSummary = formatBlocks((state.nearbyBlocks ?? []).slice(0, 10));
      if (blocksSummary) {
        lines.push(`块:${blocksSummary}`);
      } else if (curr.blockSig !== prev.blockSig || isIssueTrigger) {
        lines.push('块:无');
      }
    } else {
      curr.lastBlockScanPos = prev.lastBlockScanPos;
    }

    if (self.surroundings && (movedFromSurroundings >= 8 || isIssueTrigger)) {
      lines.push(`周:${self.surroundings}`);
    } else {
      curr.lastSurroundingsPos = prev.lastSurroundingsPos;
    }

    if (isIssueTrigger || movedFromBlockScan >= 12) {
      const distantStr = formatDistantLandmarks(state, landmarks);
      if (distantStr) {
        lines.push(`远地标:${distantStr}`);
      }
    }
  }

  const fs = state.flowerstone;
  if (fs && fs.available) {
    const fsParts: string[] = [];
    if (fs.pendingRequests && fs.pendingRequests.length > 0) {
      fsParts.push(
        `待处理互传:${fs.pendingRequests.map((r) => `${r.from}(${r.type},剩${r.remainingSeconds}s)`).join(',')}`,
      );
    }
    if (fs.nearbyStone) {
      fsParts.push(`附近石碑:${fs.nearbyStone.name ?? '魔法石'}`);
    }
    if (!prev) {
      const stones = [...(fs.personalStones ?? []), ...(fs.publicStones ?? [])].slice(0, 6);
      if (stones.length > 0) {
        fsParts.push(`传送点:${stones.map((s) => s.name).join('/')}`);
      }
      if (fs.deathPoint) {
        fsParts.push(`死亡点:(${fs.deathPoint.x},${fs.deathPoint.y},${fs.deathPoint.z})`);
      }
    }
    if (fsParts.length > 0) {
      lines.push(`花柠:${fsParts.join(' | ')}`);
    }
  }

  if (newChatLines.length > 0) {
    lines.push(`新聊天:\n${newChatLines.join('\n')}`);
  }
  if (recalledDiaryText) {
    lines.push(`【临时调取日记】\n${recalledDiaryText}`);
  }

  return { text: lines.join('\n'), baseline: curr };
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
当前Goal: ${memory.currentGoal ? `${memory.currentGoal.title} (${memory.currentGoal.progress})` : '无'}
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
当前目标: ${memory.currentGoal ? memory.currentGoal.title : '无'} | 阶段规划: ${memory.plan.summary}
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
当前目标: ${memory.currentGoal ? `${memory.currentGoal.title} (${memory.currentGoal.progress})` : '无'}
家坐标: ${memory.homePos ? JSON.stringify(memory.homePos) : '无'}
当前笔记(${memory.notes.length}条): ${memory.notes.join(' | ') || '无'}
最近行动: ${memory.recentHistory.map((h) => `${h.action}->${h.result ?? ''}`).join(' ; ') || '无'}
最近聊天: ${memory.recentChat.map((c) => `${c.sender}:${c.message}`).join(' ; ') || '无'}

请压缩并输出 JSON。`;
}
