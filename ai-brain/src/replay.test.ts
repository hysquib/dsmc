import assert from 'node:assert/strict';
import fs from 'node:fs';
import { AutonomousAgent, type BridgeLike, type LlmLike } from './agent.js';
import type { AppConfig } from './config.js';
import type { ChatMessage, CompletionWithRaw } from './deepseekClient.js';
import type { WorldState } from './types.js';

function makeWorldState(overrides: Partial<NonNullable<WorldState['self']>> = {}, hostiles = false): WorldState {
  return {
    type: 'state',
    inWorld: true,
    self: {
      username: 'deepseek',
      pos: { x: 10, y: 64, z: 20 },
      yaw: 0,
      pitch: 0,
      health: 20,
      maxHealth: 20,
      food: 20,
      saturation: 5,
      air: 300,
      maxAir: 300,
      xpLevel: 0,
      onFire: false,
      inWater: false,
      submerged: false,
      onGround: true,
      alive: true,
      dimension: 'minecraft:overworld',
      biome: 'minecraft:plains',
      timeOfDay: 2000,
      isDay: true,
      isRaining: false,
      lightLevel: 15,
      heldItem: 'minecraft:stone_pickaxe',
      selectedSlot: 0,
      currentAction: 'idle',
      effects: [],
      ...overrides,
    },
    inventory: [{ section: 'main', slot: 0, id: 'minecraft:oak_log', name: 'Oak Log', count: 6 }],
    nearbyEntities: hostiles
      ? [{ id: 99, type: 'minecraft:zombie', name: 'Zombie', category: 'hostile', x: 12, y: 64, z: 20, dist: 2.5, health: 20 }]
      : [],
    nearbyBlocks: [{ id: 'minecraft:oak_log', count: 4, x: 14, y: 64, z: 20, dist: 4 }],
  };
}

async function runReplayTest(): Promise<void> {
  const tmpDir = '/tmp/dsmc-replay-test';
  fs.rmSync(tmpDir, { recursive: true, force: true });

  const sentActions: Array<{ id: string; action: string; params: Record<string, unknown> }> = [];
  let seq = 0;

  const fakeBridge: BridgeLike = {
    connect() {},
    close() {},
    isConnected: () => true,
    requestState() {},
    sendAction(action, params = {}) {
      const id = `act-${++seq}`;
      sentActions.push({ id, action, params });
      return id;
    },
    sendChat() {},
  };

  // Controlled LLM stub so we can simulate an in-flight stale response arriving AFTER reflex flee!
  let resolveSlowLlm: ((v: CompletionWithRaw<unknown> | null) => void) | null = null;
  let llmCallNum = 0;

  const fakeLlm: LlmLike = {
    async completeJsonWithRaw<T>(_model: string, _messages: ChatMessage[]): Promise<CompletionWithRaw<T> | null> {
      llmCallNum += 1;
      if (llmCallNum === 1) {
        // Call 1: Start mining wood for player's goal
        const parsed = {
          thought: '先帮玩家收集16个原木',
          chat: '',
          action: 'gather',
          params: { block: 'log', count: 4 },
          goalUpdate: { status: 'set', title: '收集16个原木', source: 'player', progress: '6/16', targetCount: 16, currentCount: 6 },
        };
        return { parsed: parsed as T, rawContent: JSON.stringify(parsed), usage: { cacheHit: 500, cacheMiss: 100, output: 60 } };
      }
      if (llmCallNum === 2) {
        // Call 2: Slow in-flight tactical call that will resolve AFTER reflex flee has already started!
        return await new Promise<CompletionWithRaw<T> | null>((resolve) => {
          resolveSlowLlm = resolve as (v: CompletionWithRaw<unknown> | null) => void;
        });
      }
      // Call 3: Post-escape resume decision
      const parsed = {
        thought: '安全脱险啦，继续收集剩下的原木！',
        chat: '',
        action: 'gather',
        params: { block: 'log', count: 4 },
      };
      return { parsed: parsed as T, rawContent: JSON.stringify(parsed), usage: { cacheHit: 800, cacheMiss: 60, output: 40 } };
    },
  };

  const config: AppConfig = {
    bridgeWsUrl: 'ws://localhost:25580',
    deepseekApiKey: 'test-key',
    deepseekBaseUrl: 'https://api.deepseek.com',
    chatModel: 'deepseek-chat',
    reasonerModel: 'deepseek-reasoner',
    botUsername: 'deepseek',
    botPersona: 'test',
    decisionIntervalMs: 8000,
    busyCheckIntervalMs: 25000,
    plannerIntervalMs: 900000,
    diaryIntervalMs: 3600000,
    compressIntervalMs: 7200000,
    idleSleepMs: 1800000,
    sessionMaxTurns: 24,
    chatCooldownMs: 12000,
    memoryPath: `${tmpDir}/memory.json`,
  };

  const agent = new AutonomousAgent(config, { bridge: fakeBridge, llm: fakeLlm });

  // Step 1: Enter world -> triggers Call 1 -> dispatches gather (act-1) & sets player goal (6/16)
  agent.handleBridgeMessage(makeWorldState({ health: 20 }, false));
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(sentActions.length, 1, 'Should dispatch initial gather');
  assert.equal(sentActions[0].action, 'gather');
  const gatherId = sentActions[0].id;
  assert.equal(agent.getActiveActionId(), gatherId);
  assert.equal(agent.memory.data.currentGoal?.title, '收集16个原木');

  // Step 2: Player sends a direct chat -> starts slow in-flight LLM Call 2 while mining
  agent.handleBridgeMessage({
    type: 'chat',
    subtype: 'player_chat',
    sender: 'Alice',
    message: 'deepseek 加油呀',
  });
  await new Promise((r) => setTimeout(r, 30));
  assert.equal(llmCallNum, 2, 'Slow LLM Call 2 should be in-flight');

  // Step 3: Low HP (6) + Zombie within 2.5m -> runReflexes fires FLEE (act-2) & increments epoch!
  const epochBefore = agent.getDecisionEpoch();
  agent.handleBridgeMessage(makeWorldState({ health: 6 }, true));
  assert.equal(sentActions.length, 2, 'Reflex should immediately send flee');
  assert.equal(sentActions[1].action, 'flee');
  const fleeId = sentActions[1].id;
  assert.equal(agent.getActiveActionId(), fleeId);
  assert.equal(agent.getDecisionEpoch(), epochBefore + 1, 'Decision epoch must increment on reflex flee');
  assert.equal(agent.memory.data.currentGoal?.status, 'paused', 'Goal should be paused during emergency escape');

  // Step 4: Stale in-flight LLM Call 2 finally returns "mine_block" -> MUST BE DISCARDED!
  const staleDecision = {
    thought: '继续挖矿',
    chat: '好哒我在挖矿',
    action: 'mine_block',
    params: { x: 14, y: 64, z: 20 },
  };
  resolveSlowLlm!({
    parsed: staleDecision,
    rawContent: JSON.stringify(staleDecision),
    usage: { cacheHit: 700, cacheMiss: 50, output: 45 },
  });
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(sentActions.length, 2, 'Stale LLM response MUST NOT interrupt active flee!');
  assert.equal(agent.getActiveActionId(), fleeId, 'Active action must remain flee');

  // Step 5: Late cancelled receipt for old gather (act-1) arrives -> attributed to act-1, MUST NOT clear busy!
  agent.handleBridgeMessage({
    type: 'action_result',
    actionId: gatherId,
    action: 'gather',
    status: 'cancelled',
    detail: 'Superseded by flee',
  });
  assert.equal(agent.currentActionBusy, true, 'Late receipt from old gather MUST NOT clear flee busy flag!');
  assert.equal(agent.getActiveActionId(), fleeId);

  const gatherHist = agent.memory.data.recentHistory.find((h) => h.actionId === gatherId);
  const fleeHist = agent.memory.data.recentHistory.find((h) => h.actionId === fleeId);
  assert.ok(gatherHist?.result?.startsWith('interrupted_by_reflex'), `Old gather receipt should be marked interrupted_by_reflex, got: ${gatherHist?.result}`);
  assert.equal(fleeHist?.result, undefined, 'Flee history entry must NOT be overwritten by old gather receipt!');

  // Step 6: Flee completes (safe!) -> clears busy, resumes paused goal, and triggers Call 3 to resume gathering!
  agent.handleBridgeMessage(makeWorldState({ health: 6, pos: { x: 30, y: 64, z: 20 } }, false));
  agent.handleBridgeMessage({
    type: 'action_result',
    actionId: fleeId,
    action: 'flee',
    status: 'completed',
    detail: 'Arrived safely at (30, 64, 20)',
  });
  await new Promise((r) => setTimeout(r, 40));

  assert.equal(agent.memory.data.currentGoal?.status, 'active', 'Goal should automatically resume after escaping!');
  assert.equal(agent.memory.data.currentGoal?.title, '收集16个原木', 'Original player goal must be preserved!');
  assert.equal(sentActions.length, 3, 'Should dispatch resumed gather after escape');
  assert.equal(sentActions[2].action, 'gather');

  agent.stop();
  fs.rmSync(tmpDir, { recursive: true, force: true });
  console.log('✅ OFFLINE EVENT REPLAY TEST PASSED (escape protected, actionId attributed, goal resumed)!');
}

import { buildTurnDeltaPrompt, deriveSurvivalHint } from './prompts.js';
import { MemoryStore } from './memory.js';

function testSurvivalHintStates(): void {
  // 1. Empty-handed start
  const empty = makeWorldState();
  empty.inventory = [];
  assert.ok(deriveSurvivalHint(empty)?.includes('gather log'), 'Empty-handed should suggest gather log');

  // 2. Gifted cobblestone + sticks + nearby crafting_table -> skip straight to stone_pickaxe!
  const gifted = makeWorldState();
  gifted.inventory = [
    { section: 'main', slot: 0, id: 'minecraft:cobblestone', name: 'Cobblestone', count: 3 },
    { section: 'main', slot: 1, id: 'minecraft:stick', name: 'Stick', count: 2 },
  ];
  gifted.nearbyBlocks = [{ id: 'minecraft:crafting_table', count: 1, x: 11, y: 64, z: 20, dist: 1 }];
  assert.ok(deriveSurvivalHint(gifted)?.includes('stone_pickaxe'), 'Gifted materials should skip straight to stone_pickaxe');

  // 3. Already owns stone_pickaxe -> skip early-game wood/stone ladder completely!
  const owned = makeWorldState();
  owned.inventory = [{ section: 'main', slot: 0, id: 'minecraft:stone_pickaxe', name: 'Stone Pickaxe', count: 1 }];
  assert.equal(deriveSurvivalHint(owned), null, 'Already owning stone_pickaxe should skip early-game hints');

  // 4. Inside spawn protection -> advise AWAY_SPAWN explore immediately
  const protectedState = makeWorldState({ spawnDist: 8, spawnProtected: true });
  assert.ok(deriveSurvivalHint(protectedState)?.includes('AWAY_SPAWN'), 'Spawn-protected state should suggest AWAY_SPAWN');

  // 5. Nighttime near bed with stone pickaxe -> suggest sleep_in_bed
  const nightWithBed = makeWorldState({ canSleep: true, isDay: false, dayPhase: '夜晚(有怪,可睡觉)' }, false);
  nightWithBed.inventory = [{ section: 'main', slot: 0, id: 'minecraft:stone_pickaxe', name: 'Stone Pickaxe', count: 1 }];
  nightWithBed.nearbyBlocks = [{ id: 'minecraft:white_bed', count: 1, x: 12, y: 64, z: 20, dist: 3 }];
  assert.ok(deriveSurvivalHint(nightWithBed)?.includes('sleep_in_bed'), 'Night with nearby bed should suggest sleep_in_bed');
}

function testPerceptionAndSpatialMemory(): void {
  const tmpDir = '/tmp/dsmc-perception-test';
  fs.rmSync(tmpDir, { recursive: true, force: true });
  const memory = new MemoryStore(`${tmpDir}/memory.json`);

  // 1. Turn 0 prompt must include compass facing, dusk dayPhase + light, 8-way surroundings, entity & block bearings/coords
  const t0State = makeWorldState({
    pos: { x: 10, y: 64, z: 20 },
    yaw: -90, // facing +X (东E)
    facing: '东E',
    lookingAt: 'oak_log@14,64,20',
    dayPhase: '傍晚快天黑',
    envLocation: '露天',
    lightLevel: 12,
    blockLight: 0,
    surroundings: 'N:平畅 NE:平畅 E:平畅 SE:平畅 S:水域 SW:平畅 W:墙堵 NW:平畅',
  }, true);
  t0State.nearbyBlocks = [
    { id: 'minecraft:oak_log', count: 4, x: 14, y: 64, z: 20, dist: 4, dir: '东E' },
    { id: 'minecraft:crafting_table', count: 1, x: 12, y: 64, z: 20, dist: 2, dir: '东E' },
  ];
  memory.observeLandmarks(t0State);
  assert.equal(memory.data.landmarks.length, 1, 'Should record nearby crafting_table as landmark');
  assert.equal(memory.data.landmarks[0].label, '工作台');

  const t0 = buildTurnDeltaPrompt(t0State, '测试初始视角', null, [], null, null, memory.data.landmarks);
  assert.ok(t0.text.includes('朝:东E'), `Turn 0 should include facing 东E, got:\n${t0.text}`);
  assert.ok(t0.text.includes('视:oak_log@14,64,20'), 'Turn 0 should include lookingAt');
  assert.ok(t0.text.includes('时:傍晚快天黑(露天,光12/火0)'), `Turn 0 should include dusk/light phase, got:\n${t0.text}`);
  assert.ok(t0.text.includes('周:N:平畅'), 'Turn 0 should include 8-way surroundings');
  assert.ok(t0.text.includes('Zombie(id=99,东E 2.5m@12,64,20)'), `Turn 0 entities should have dir+coords, got:\n${t0.text}`);
  assert.ok(t0.text.includes('oak_logx4(东E 4m@14,64,20)'), `Turn 0 blocks should have dir+coords, got:\n${t0.text}`);

  // 2. Cumulative movement check: two 4m steps (< 6m each, total 8m >= 6m) with identical block list -> second step MUST emit 块:
  const step1State = makeWorldState({ pos: { x: 14, y: 64, z: 20 }, dayPhase: '傍晚快天黑', envLocation: '露天', lightLevel: 12 }, false);
  step1State.nearbyBlocks = t0State.nearbyBlocks;
  const t1 = buildTurnDeltaPrompt(step1State, '空闲自主决策', null, [], null, t0.baseline, memory.data.landmarks);
  assert.ok(!t1.text.includes('\n块:'), 'After only 4m with same blocks, 块: may stay quiet to save tokens');

  const step2State = makeWorldState({ pos: { x: 18, y: 64, z: 20 }, dayPhase: '傍晚快天黑', envLocation: '露天', lightLevel: 12 }, false);
  step2State.nearbyBlocks = t0State.nearbyBlocks;
  const t2 = buildTurnDeltaPrompt(step2State, '空闲自主决策', null, [], null, t1.baseline, memory.data.landmarks);
  assert.ok(t2.text.includes('\n块:oak_logx4'), `Second 4m step (total 8m >= 6m) MUST emit 块:, got:\n${t2.text}`);

  // 3. Action stuck trigger with 0 movement MUST immediately refresh 块: and 周:
  const stuckState = makeWorldState({
    pos: { x: 18, y: 64, z: 20 },
    facing: '西W',
    dayPhase: '夜晚(有怪,可睡觉)',
    envLocation: '露天',
    lightLevel: 4,
    surroundings: 'N:墙堵 NE:平畅 E:平畅 SE:平畅 S:平畅 SW:平畅 W:平畅 NW:平畅',
  }, false);
  stuckState.nearbyBlocks = step2State.nearbyBlocks;
  const t3 = buildTurnDeltaPrompt(stuckState, '动作stuck:gather(Cannot reach)', null, [], null, t2.baseline, memory.data.landmarks);
  assert.ok(t3.text.includes('\n块:'), 'Stuck trigger MUST refresh nearby blocks even when moved=0');
  assert.ok(t3.text.includes('\n周:N:墙堵'), 'Stuck trigger MUST refresh 8-way surroundings');
  assert.ok(t3.text.includes('时:夜晚(有怪,可睡觉)'), 'DayPhase flip to night MUST be reported');

  // 4. Moving 30m East away from crafting_table surfaces 远地标:工作台(西W 30m@12,64,20)
  const farState = makeWorldState({
    pos: { x: 42, y: 64, z: 20 },
    dayPhase: '夜晚(有怪,可睡觉)',
    envLocation: '露天',
    lightLevel: 4,
  }, false);
  farState.nearbyBlocks = [{ id: 'minecraft:coal_ore', count: 3, x: 44, y: 63, z: 20, dist: 2.2 }];
  memory.observeLandmarks(farState);
  const tFar = buildTurnDeltaPrompt(farState, '动作completed:explore', null, [], null, t3.baseline, memory.data.landmarks);
  assert.ok(tFar.text.includes('远地标:工作台(西W 30m@12,64,20)'), `Far state should report distant landmark with compass bearing, got:\n${tFar.text}`);

  // 5. Returning to (12,64,20) when crafting_table is broken (empty nearbyBlocks) prunes stale landmark
  const returnedMissing = makeWorldState({ pos: { x: 12, y: 64, z: 20 } }, false);
  returnedMissing.nearbyBlocks = [];
  memory.observeLandmarks(returnedMissing);
  assert.equal(memory.data.landmarks.length, 0, 'Missing workstation right next to player should prune stale landmark');

  fs.rmSync(tmpDir, { recursive: true, force: true });
  console.log('✅ PERCEPTION, COMPASS, DAY/NIGHT & SPATIAL LANDMARK TEST PASSED!');
}

async function testSpawnProtectionAutoEscape(): Promise<void> {
  const tmpDir = '/tmp/dsmc-spawn-escape-test';
  fs.rmSync(tmpDir, { recursive: true, force: true });

  const sentActions: Array<{ id: string; action: string; params: Record<string, unknown> }> = [];
  let seq = 0;
  let llmCalls = 0;

  const fakeBridge: BridgeLike = {
    connect() {},
    close() {},
    isConnected: () => true,
    requestState() {},
    sendAction(action, params = {}) {
      const id = `esc-${++seq}`;
      sentActions.push({ id, action, params });
      return id;
    },
    sendChat() {},
  };

  const fakeLlm: LlmLike = {
    async completeJsonWithRaw<T>(_model: string, _messages: ChatMessage[]): Promise<CompletionWithRaw<T> | null> {
      llmCalls += 1;
      const parsed = {
        thought: '采集木头',
        chat: '',
        action: 'gather',
        params: { block: 'log', count: 3 },
      };
      return { parsed: parsed as T, rawContent: JSON.stringify(parsed), usage: { cacheHit: 400, cacheMiss: 80, output: 40 } };
    },
  };

  const config: AppConfig = {
    bridgeWsUrl: 'ws://localhost:25580',
    deepseekApiKey: 'test-key',
    deepseekBaseUrl: 'https://api.deepseek.com',
    chatModel: 'deepseek-chat',
    reasonerModel: 'deepseek-reasoner',
    botUsername: 'deepseek',
    botPersona: 'test',
    decisionIntervalMs: 8000,
    busyCheckIntervalMs: 25000,
    plannerIntervalMs: 900000,
    diaryIntervalMs: 3600000,
    compressIntervalMs: 7200000,
    idleSleepMs: 1800000,
    sessionMaxTurns: 24,
    chatCooldownMs: 12000,
    memoryPath: `${tmpDir}/memory.json`,
  };

  const agent = new AutonomousAgent(config, { bridge: fakeBridge, llm: fakeLlm });
  agent.handleBridgeMessage(makeWorldState({ spawnDist: 5, spawnProtected: false }));
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(sentActions.length, 1);
  assert.equal(llmCalls, 1);
  const gatherId = sentActions[0].id;

  // Receive SPAWN_PROTECTED failure -> should auto-dispatch explore(AWAY_SPAWN, 30) WITHOUT calling LLM!
  agent.handleBridgeMessage({
    type: 'action_result',
    actionId: gatherId,
    action: 'gather',
    status: 'failed',
    detail: 'SPAWN_PROTECTED: Cannot break oak_log at 14, 64, 20 (protected area). Explore AWAY_SPAWN 30+ blocks!',
  });
  await new Promise((r) => setTimeout(r, 30));

  assert.equal(llmCalls, 1, 'SPAWN_PROTECTED auto-escape MUST NOT burn an LLM call!');
  assert.equal(sentActions.length, 2, 'Should auto-dispatch explore(AWAY_SPAWN)');
  assert.equal(sentActions[1].action, 'explore');
  assert.equal(sentActions[1].params.direction, 'AWAY_SPAWN');
  assert.equal(sentActions[1].params.distance, 30);

  agent.stop();
  fs.rmSync(tmpDir, { recursive: true, force: true });
  console.log('✅ SPAWN PROTECTION AUTO-ESCAPE TEST PASSED!');
}

testSurvivalHintStates();
testPerceptionAndSpatialMemory();
runReplayTest()
  .then(() => testSpawnProtectionAutoEscape())
  .catch((err) => {
    console.error('❌ REPLAY TEST FAILED:', err);
    process.exit(1);
  });
