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

import { deriveSurvivalHint } from './prompts.js';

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
runReplayTest()
  .then(() => testSpawnProtectionAutoEscape())
  .catch((err) => {
    console.error('❌ REPLAY TEST FAILED:', err);
    process.exit(1);
  });
