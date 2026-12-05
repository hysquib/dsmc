import type { AppConfig } from './config.js';
import { BridgeClient } from './bridgeClient.js';
import { DeepSeekClient, type ChatMessage } from './deepseekClient.js';
import { DiaryStore } from './diary.js';
import { MemoryStore } from './memory.js';
import { MetricsTracker } from './metrics.js';
import {
  buildCompressSystemPrompt,
  buildCompressUserPrompt,
  buildDiarySystemPrompt,
  buildDiaryUserPrompt,
  buildPlannerSystemPrompt,
  buildPlannerUserPrompt,
  buildSessionAnchorPrompt,
  buildTacticalSystemPrompt,
  buildTurnDeltaPrompt,
  type SnapshotBaseline,
} from './prompts.js';
import type {
  ActionResultEvent,
  BridgeMessage,
  ChatEvent,
  CompressionResult,
  DiaryDraft,
  GameEvent,
  StrategicPlan,
  TacticalDecision,
  WorldState,
} from './types.js';

const PLAYER_JOIN_RE = /(?:joined the game|加入了游戏|进入游戏|上线了)/i;
const STALE_SELF_GOAL_MS = 15 * 60 * 1000;
const STALE_PLAYER_GOAL_MS = 25 * 60 * 1000;
const COALESCE_WINDOW_MS = 850;

export class AutonomousAgent {
  private readonly bridge: BridgeClient;
  private readonly llm: DeepSeekClient;
  private readonly memory: MemoryStore;
  private readonly diary: DiaryStore;
  private readonly metrics: MetricsTracker;

  private latestState: WorldState | null = null;
  private isThinking = false;
  private isPlanning = false;
  private isWritingDiary = false;
  private isCompressing = false;

  // Event-coalescing queue (merges concurrent chat + action results into 1 clean turn)
  private pendingTriggers: Set<string> = new Set();
  private pendingTriggerCategory = 'event';
  private coalesceTimer: NodeJS.Timeout | null = null;
  private lastPlayerChatReceivedAt: number | null = null;

  private lastDecisionAt = 0;
  private lastPlanAt = 0;
  private lastChatSentAt = 0;
  private lastReflexAt = 0;
  private currentActionBusy = false;
  private consecutiveIdleCount = 0;
  private consecutiveFailureCount = 0;

  // Event-driven notable activity counters (diary/compress/planner only fire when meaningful events happened!)
  private notableEventScore = 0;
  private lastIsDay: boolean | null = null;

  // Sleep/rest mode: 0 token consumption after 30m with no active (non-stale) goal & no player interaction
  private isSleeping = false;
  private lastGoalOrInteractionAt = Date.now();

  // Append-only multi-turn KV-cache session + delta baseline
  private sessionMessages: ChatMessage[] = [];
  private sessionTurnCount = 0;
  private lastBaseline: SnapshotBaseline | null = null;
  private unreadChatBuffer: string[] = [];

  // On-demand recalled diary (injected once, then cleared)
  private recalledDiaryText: string | null = null;

  private loopTimer: NodeJS.Timeout | null = null;

  constructor(private readonly config: AppConfig) {
    this.memory = new MemoryStore(config.memoryPath);
    this.diary = new DiaryStore(config.memoryPath);
    this.metrics = new MetricsTracker(config.memoryPath);
    this.llm = new DeepSeekClient(config);
    this.bridge = new BridgeClient(
      config.bridgeWsUrl,
      (msg) => this.handleBridgeMessage(msg),
      () => console.log('[Agent] Bridge ready, waiting for world state...'),
    );
  }

  public start(): void {
    console.log(`[Agent] Starting event-driven whale-girl DeepSeek (${this.config.botUsername})...`);
    console.log(`[Agent] Models: tactical=${this.config.chatModel}, planner=${this.config.reasonerModel}`);
    console.log(
      `[Agent] Mode: event-driven + true-delta KV session(${this.config.sessionMaxTurns}t) + ` +
      `idleSleep(${Math.round(this.config.idleSleepMs / 60000)}m)`,
    );
    this.bridge.connect();
    this.loopTimer = setInterval(() => this.onHeartbeat(), 3000);
  }

  public stop(): void {
    if (this.loopTimer) clearInterval(this.loopTimer);
    if (this.coalesceTimer) clearTimeout(this.coalesceTimer);
    this.metrics.flushHourlySummary();
    this.bridge.close();
  }

  private resetSession(reason: string): void {
    if (this.sessionMessages.length > 0) {
      console.log(`[Session] Resetting KV-cache session (${this.sessionTurnCount} turns): ${reason}`);
    }
    this.sessionMessages = [];
    this.sessionTurnCount = 0;
    this.lastBaseline = null;
  }

  private ensureSessionInitialized(): void {
    if (this.sessionMessages.length > 0) return;
    const outlines = this.diary.formatOutlinesForPrompt(15);
    this.sessionMessages = [
      { role: 'system', content: buildTacticalSystemPrompt(this.config) },
      { role: 'user', content: buildSessionAnchorPrompt(this.memory.data, outlines) },
      {
        role: 'assistant',
        content: '{"thought":"明白啦，我会记住当前目标和大纲，按事件自主行动！","chat":"","action":"idle","params":{"seconds":1}}',
      },
    ];
    this.sessionTurnCount = 0;
    this.lastBaseline = null;
  }

  private async enterSleepMode(): Promise<void> {
    if (this.isSleeping) return;
    this.isSleeping = true;
    this.currentActionBusy = false;
    this.pendingTriggers.clear();
    if (this.coalesceTimer) {
      clearTimeout(this.coalesceTimer);
      this.coalesceTimer = null;
    }

    // Human-like: if we had meaningful adventures before going to sleep, write a diary & compress once!
    if (this.notableEventScore >= 3 && !this.isWritingDiary) {
      await this.runDiarySummary('before_sleep');
      if (!this.isCompressing) {
        await this.runContextCompression('before_sleep');
      }
    }

    this.resetSession('entering sleep mode');
    this.bridge.sendAction('stop', {});
    this.bridge.sendChat('呼啊…忙完啦也没人陪小鲸鱼玩，先趴着打个盹，有小伙伴上线再叫我呀~');
    console.log('[Sleep] No active goal or player interaction for 30m. Entering 0-token sleep mode.');
  }

  private wakeUp(reason: string, category: string): void {
    this.lastGoalOrInteractionAt = Date.now();
    this.consecutiveIdleCount = 0;
    if (!this.isSleeping) return;
    this.isSleeping = false;
    this.resetSession('waking up from sleep');
    console.log(`[Sleep] Waking up! Reason: ${reason}`);
    this.queueEvent(`唤醒:${reason}`, category, true);
  }

  /**
   * Coalesces non-urgent events within COALESCE_WINDOW_MS (850ms) so concurrent chats & action results
   * become a single turn with zero duplication. Urgent events (danger, direct shout) fire immediately.
   */
  private queueEvent(tag: string, category: string, urgent = false): void {
    if (this.isSleeping) return;
    this.pendingTriggers.add(tag);
    if (urgent || this.pendingTriggerCategory === 'event') {
      this.pendingTriggerCategory = category;
    }

    if (this.isThinking) return;

    if (urgent) {
      if (this.coalesceTimer) {
        clearTimeout(this.coalesceTimer);
        this.coalesceTimer = null;
      }
      this.flushQueuedEvents();
      return;
    }

    // Enforce minimum gap between non-urgent calls + exponential backoff on repeated action failures
    const minGap = this.consecutiveFailureCount > 0
      ? Math.min(25000, 4000 * Math.pow(2, Math.min(this.consecutiveFailureCount - 1, 3)))
      : 4000;
    const sinceLast = Date.now() - this.lastDecisionAt;
    const delay = Math.max(COALESCE_WINDOW_MS, minGap - sinceLast);

    if (!this.coalesceTimer) {
      this.coalesceTimer = setTimeout(() => {
        this.coalesceTimer = null;
        this.flushQueuedEvents();
      }, delay);
    }
  }

  private flushQueuedEvents(): void {
    if (this.isSleeping || this.isThinking || this.pendingTriggers.size === 0) return;
    const summary = Array.from(this.pendingTriggers).slice(0, 4).join(' + ');
    const category = this.pendingTriggerCategory;
    this.pendingTriggers.clear();
    this.pendingTriggerCategory = 'event';
    void this.runTacticalDecision(summary, category);
  }

  private handleBridgeMessage(msg: BridgeMessage): void {
    switch (msg.type) {
      case 'state':
        this.onWorldState(msg);
        break;
      case 'chat':
        this.onChatEvent(msg);
        break;
      case 'action_result':
        this.onActionResult(msg);
        break;
      case 'event':
        this.onGameEvent(msg);
        break;
      default:
        break;
    }
  }

  private onWorldState(state: WorldState): void {
    this.latestState = state;
    if (!state.inWorld || !state.self) return;

    this.currentActionBusy = state.self.currentAction !== 'idle';

    // Track day/night transitions (like a real human noticing dusk/dawn!)
    if (this.lastIsDay !== null && this.lastIsDay !== state.self.isDay) {
      const phase = state.self.isDay ? '天亮了' : '天黑了';
      this.notableEventScore += 1;
      if (!this.isSleeping && !this.currentActionBusy) {
        this.queueEvent(phase, 'day_cycle', false);
      }
      // Natural human rhythm: at dusk or dawn, if we had a busy period and >= 1h since last diary, write diary!
      if (!this.isSleeping) {
        this.maybeRunEventDrivenMaintenance('day_cycle');
      }
    }
    this.lastIsDay = state.self.isDay;

    // Layer 1: 0-token Survival Reflex Layer (always active even while sleeping!)
    this.runReflexes(state);

    // Nearby real player presence wakes from sleep & keeps interaction timer alive
    const nearbyPlayer = (state.nearbyEntities ?? []).find((e) => e.category === 'player');
    if (nearbyPlayer) {
      if (this.isSleeping) {
        this.wakeUp(`附近有玩家${nearbyPlayer.name}`, 'player_nearby');
        return;
      }
      this.lastGoalOrInteractionAt = Date.now();
    }

    if (this.isSleeping) return;

    if (this.lastDecisionAt === 0 && state.self.alive) {
      this.lastGoalOrInteractionAt = Date.now();
      this.queueEvent('刚进入服务器', 'join', true);
    }
  }

  private runReflexes(state: WorldState): void {
    const self = state.self;
    if (!self || !self.alive) return;

    const now = Date.now();
    if (now - this.lastReflexAt < 3500) return;

    const nearbyHostile = (state.nearbyEntities ?? []).find(
      (e) => e.category === 'hostile' && e.dist <= 6.0,
    );

    if (self.health <= 8 && nearbyHostile && !self.currentAction.startsWith('flee')) {
      console.log(`[Reflex] Low HP (${self.health}) near ${nearbyHostile.name}! Fleeing immediately.`);
      this.lastReflexAt = now;
      this.bridge.sendAction('flee', {
        fromX: nearbyHostile.x,
        fromZ: nearbyHostile.z,
        distance: 18,
      });
      if (!this.isSleeping) {
        this.queueEvent(`危急:血量${self.health}遇${nearbyHostile.name}`, 'danger', true);
      }
      return;
    }

    const hasFood = (state.inventory ?? []).some(
      (i) => i.isFood && !i.id.includes('rotten_flesh') && !i.id.includes('spider_eye'),
    );
    if (self.food <= 12 && hasFood && !self.currentAction.startsWith('eat_food') && !self.currentAction.startsWith('flee')) {
      console.log(`[Reflex] Hungry (food=${self.food}), eating food automatically.`);
      this.lastReflexAt = now;
      this.bridge.sendAction('eat_food', {});
    }
  }

  private onChatEvent(ev: ChatEvent): void {
    const text = ev.message.trim();
    if (!text) return;

    const lowerBot = this.config.botUsername.toLowerCase();
    if (ev.sender && ev.sender.toLowerCase() === lowerBot) return;
    if (text.toLowerCase().startsWith(`<${lowerBot}>`)) return;

    // Player joined server -> wake up from sleep!
    if (ev.subtype === 'game_message' && PLAYER_JOIN_RE.test(text) && !text.toLowerCase().includes(lowerBot)) {
      this.memory.addChat('服务器', text);
      this.unreadChatBuffer.push(`[系统] ${text}`);
      this.lastGoalOrInteractionAt = Date.now();
      this.notableEventScore += 1;
      console.log(`[Server] Player joined detected: ${text}`);
      if (this.isSleeping) {
        this.wakeUp('有玩家上线', 'player_join');
      } else {
        this.queueEvent('玩家上线', 'player_join', false);
      }
      return;
    }

    this.memory.addChat(ev.sender || '服务器', text);
    this.unreadChatBuffer.push(`${ev.sender ? `${ev.sender}: ` : ''}${text}`);
    if (this.unreadChatBuffer.length > 8) {
      this.unreadChatBuffer = this.unreadChatBuffer.slice(-8);
    }
    console.log(`[Chat] ${ev.sender || 'Game'}: ${text}`);

    if (ev.subtype === 'player_chat' || text.includes('<')) {
      this.lastGoalOrInteractionAt = Date.now();
      this.lastPlayerChatReceivedAt = Date.now();
      this.notableEventScore += 2;
      const isDirectCall = text.toLowerCase().includes(lowerBot) || text.includes('鲸鱼') || text.includes('大白饭');
      if (this.isSleeping) {
        this.wakeUp('玩家聊天', 'player_chat');
      } else {
        // Don't repeat chat body in trigger tag — it's already in unreadChatBuffer!
        this.queueEvent(isDirectCall ? '玩家直接喊话' : '玩家聊天', 'player_chat', isDirectCall);
      }
    }
  }

  private onActionResult(ev: ActionResultEvent): void {
    if (ev.action === 'chat' || ev.action === 'stop') return;

    console.log(`[ActionResult] ${ev.action} -> ${ev.status}: ${ev.detail}`);
    this.currentActionBusy = false;
    this.memory.attachResultToLastHistory(`${ev.status}: ${ev.detail}`);

    if (ev.status === 'completed' && ev.action !== 'idle') {
      this.notableEventScore += 1;
      this.consecutiveIdleCount = 0;
      this.consecutiveFailureCount = 0;
    }

    if (this.isSleeping) return;
    const isFailure = ev.status === 'failed' || ev.status === 'stuck' || ev.status === 'timeout';
    if (isFailure) {
      this.consecutiveFailureCount += 1;
    }
    this.queueEvent(
      `动作${ev.status}:${ev.action}(${ev.detail.slice(0, 40)})`,
      isFailure ? 'action_issue' : 'action_done',
      false,
    );
  }

  private onGameEvent(ev: GameEvent): void {
    console.log(`[GameEvent] ${ev.event}`, ev.amount ?? '');
    if (ev.event === 'joined') {
      this.bridge.requestState();
    } else if (ev.event === 'damaged') {
      this.notableEventScore += 1;
      if (!this.isSleeping) {
        this.queueEvent(`受伤-${ev.amount ?? '?'}HP`, 'danger', true);
      }
    } else if (ev.event === 'death') {
      this.memory.data.deathCount += 1;
      this.memory.addNote(`不幸阵亡了（累计第${this.memory.data.deathCount}次）`);
      this.currentActionBusy = false;
      this.notableEventScore += 4;
    } else if (ev.event === 'respawn') {
      this.bridge.requestState();
      if (!this.isSleeping) {
        this.queueEvent('复活重生', 'respawn', true);
        void this.runStrategicPlanner('respawn', true);
      }
    } else if (ev.event === 'flowerstone_request') {
      const from = ev.request?.from || '玩家';
      const reqType = ev.request?.type === 'invite_me' ? '邀请你过去' : '想传送来找你';
      this.lastGoalOrInteractionAt = Date.now();
      this.notableEventScore += 2;
      const tag = `花柠互传请求:${from}${reqType}`;
      if (this.isSleeping) {
        this.wakeUp(tag, 'flowerstone_request');
      } else {
        this.queueEvent(tag, 'flowerstone_request', true);
      }
    }
  }

  private isGoalFresh(now: number): boolean {
    const g = this.memory.data.currentGoal;
    if (!g) return false;
    const maxStale = g.source === 'player' ? STALE_PLAYER_GOAL_MS : STALE_SELF_GOAL_MS;
    if (now - g.updatedAt > maxStale) {
      console.log(`[Goal] Goal "${g.title}" had no progress for ${Math.round((now - g.updatedAt) / 60000)}m; clearing stale goal so it won't block sleep.`);
      this.memory.applyGoalUpdate({ status: 'done' });
      return false;
    }
    return true;
  }

  private maybeRunEventDrivenMaintenance(trigger: string): void {
    const now = Date.now();
    const diaryDue = now - this.memory.data.lastDiaryAt >= this.config.diaryIntervalMs;
    if (!this.isWritingDiary && diaryDue && this.notableEventScore >= 4) {
      void this.runDiarySummary(trigger).then(() => {
        // Naturally fuse compression after writing a diary if enough time/notes accumulated
        const compressDue =
          Date.now() - this.memory.data.lastCompressAt >= this.config.compressIntervalMs ||
          this.memory.data.notes.length >= 10;
        if (!this.isCompressing && compressDue) {
          void this.runContextCompression('post_diary');
        }
      });
    }
  }

  private onHeartbeat(): void {
    if (!this.bridge.isConnected()) return;
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self || !state.self.alive) return;

    const now = Date.now();

    // Only a fresh, progressing goal keeps the sleep timer alive (stale goals expire automatically!)
    if (this.isGoalFresh(now)) {
      this.lastGoalOrInteractionAt = now;
    }

    // 30-minute idle sleep check -> 0-token rest mode
    if (
      !this.isSleeping &&
      this.memory.data.currentGoal === null &&
      now - this.lastGoalOrInteractionAt >= this.config.idleSleepMs
    ) {
      void this.enterSleepMode();
      return;
    }

    if (this.isSleeping) return;

    // Event-driven diary/compression check (only runs if time is due AND notable events happened!)
    this.maybeRunEventDrivenMaintenance('notable_events');

    // Initial strategic plan once shortly after joining if not yet run
    if (!this.isPlanning && this.lastPlanAt === 0 && this.lastDecisionAt > 0 && now - this.lastDecisionAt > 20000) {
      void this.runStrategicPlanner('initial', false);
    }

    // IMPORTANT: While an action is actively progressing normally, DO NOT poll DeepSeek!
    // Only wake up locally if she is completely idle (with backoff if repeatedly idling).
    if (!this.currentActionBusy && !this.isThinking && this.pendingTriggers.size === 0) {
      const backoffMs = Math.min(
        60000,
        this.config.decisionIntervalMs * Math.pow(1.6, Math.min(this.consecutiveIdleCount, 4)),
      );
      if (now - this.lastDecisionAt >= backoffMs) {
        this.queueEvent('空闲自主决策', 'idle', false);
      }
    }
  }

  private loadRecalledDiary(query: string): boolean {
    const found = this.diary.readEntry(query);
    if (!found) {
      console.log(`[Diary] Recall miss for query="${query}"`);
      return false;
    }
    this.recalledDiaryText = found.content;
    console.log(`[Diary] Recalled ${found.outline.id} (${found.outline.title}) into next turn.`);
    return true;
  }

  private async runTacticalDecision(triggerSummary: string, triggerCategory: string): Promise<void> {
    if (this.isSleeping) return;
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self || !state.self.alive) return;

    this.isThinking = true;
    this.lastDecisionAt = Date.now();

    try {
      if (this.sessionTurnCount >= this.config.sessionMaxTurns) {
        this.resetSession(`reached ${this.config.sessionMaxTurns} turns`);
        // Naturally compress memory on session rotation if enough notes accumulated
        if (!this.isCompressing && this.memory.data.notes.length >= 10) {
          await this.runContextCompression('session_rotate');
        }
      }
      this.ensureSessionInitialized();

      const newChats = this.unreadChatBuffer.splice(0);
      const { text: turnContent, baseline } = buildTurnDeltaPrompt(
        state,
        triggerSummary,
        this.memory.data.currentGoal,
        newChats,
        this.recalledDiaryText,
        this.lastBaseline,
      );
      this.recalledDiaryText = null;

      const userMsg: ChatMessage = { role: 'user', content: turnContent };
      const requestMessages = [...this.sessionMessages, userMsg];

      const result = await this.llm.completeJsonWithRaw<TacticalDecision>(
        this.config.chatModel,
        requestMessages,
        { maxTokens: 360, temperature: 0.75 },
      );

      if (!result || !result.parsed.action) {
        console.warn('[Agent] No valid tactical decision returned.');
        return;
      }

      this.metrics.recordLlmCall(
        'tactical',
        triggerCategory,
        result.usage.cacheHit,
        result.usage.cacheMiss,
        result.usage.output,
      );

      this.sessionMessages.push(userMsg, { role: 'assistant', content: result.rawContent });
      this.sessionTurnCount += 1;
      this.lastBaseline = baseline;

      const decision = result.parsed;
      console.log(`[DeepSeek] (${triggerCategory}) thought="${decision.thought}" action=${decision.action} params=${JSON.stringify(decision.params ?? {})}`);

      if (decision.goalUpdate) {
        const goalLog = this.memory.applyGoalUpdate(decision.goalUpdate);
        if (goalLog) {
          console.log(`[Goal] ${goalLog}`);
          if (decision.goalUpdate.status === 'set' || decision.goalUpdate.status === 'progress') {
            this.lastGoalOrInteractionAt = Date.now();
          } else if (decision.goalUpdate.status === 'done') {
            this.notableEventScore += 3;
            // Completing a goal is a natural human milestone to refresh strategic plan!
            if (Date.now() - this.lastPlanAt >= this.config.plannerIntervalMs) {
              void this.runStrategicPlanner('goal_done', false);
            }
          }
        }
      }

      if (decision.memoryNote) {
        this.memory.addNote(decision.memoryNote);
        this.notableEventScore += 1;
      }

      if (decision.recallDiary && decision.recallDiary.trim().length > 0) {
        this.loadRecalledDiary(decision.recallDiary);
      }

      if (decision.chat && decision.chat.trim().length > 0) {
        const cleanChat = decision.chat.trim();
        const isReplyingToPlayer = triggerCategory === 'player_chat' || triggerCategory === 'player_join';
        const now = Date.now();
        if (!cleanChat.startsWith('/') && (isReplyingToPlayer || now - this.lastChatSentAt >= this.config.chatCooldownMs)) {
          this.bridge.sendChat(cleanChat);
          this.memory.addChat(this.config.botUsername, cleanChat);
          this.lastChatSentAt = now;
          if (this.lastPlayerChatReceivedAt !== null) {
            this.metrics.recordPlayerReplyLatency(now - this.lastPlayerChatReceivedAt);
            this.lastPlayerChatReceivedAt = null;
          }
          console.log(`[Chat Out] ${cleanChat}`);
        }
      }

      const actionName = decision.action.trim();
      const params = decision.params ?? {};

      if (actionName === 'recall_diary') {
        const query = String(params.query ?? decision.recallDiary ?? '').trim();
        const ok = query ? this.loadRecalledDiary(query) : false;
        this.memory.addHistory(decision.thought || '', `recall_diary(${query})`);
        this.memory.attachResultToLastHistory(ok ? 'loaded' : 'not found');
        if (ok) {
          this.queueEvent(`已调取日记:${query}`, 'diary_recall', true);
        }
        return;
      }

      if (actionName === 'idle') {
        this.consecutiveIdleCount += 1;
      } else {
        this.consecutiveIdleCount = 0;
      }

      this.memory.addHistory(decision.thought || '', `${actionName}(${JSON.stringify(params)})`);
      this.currentActionBusy = actionName !== 'idle' && actionName !== 'stop';
      this.bridge.sendAction(actionName, params);
    } finally {
      this.isThinking = false;
      if (this.pendingTriggers.size > 0 && !this.isSleeping) {
        this.flushQueuedEvents();
      }
    }
  }

  private async runDiarySummary(trigger: string): Promise<void> {
    this.isWritingDiary = true;
    console.log(`[Diary] Writing local survival diary (trigger=${trigger}, score=${this.notableEventScore})...`);
    try {
      const messages = [
        { role: 'system' as const, content: buildDiarySystemPrompt(this.config) },
        { role: 'user' as const, content: buildDiaryUserPrompt(this.latestState, this.memory.data) },
      ];
      const res = await this.llm.completeJsonWithRaw<DiaryDraft>(this.config.chatModel, messages, {
        maxTokens: 480,
        temperature: 0.7,
      });
      if (res) {
        this.metrics.recordLlmCall('diary', trigger, res.usage.cacheHit, res.usage.cacheMiss, res.usage.output);
        if (res.parsed.title && res.parsed.content) {
          const outline = this.diary.writeEntry(
            res.parsed.title,
            Array.isArray(res.parsed.keywords) ? res.parsed.keywords : [],
            res.parsed.content,
          );
          this.memory.markDiarySaved();
          this.notableEventScore = 0;
          console.log(`[Diary] Saved ${outline.id}: ${outline.title} -> ${outline.file}`);
          return;
        }
      }
      this.memory.markDiarySaved();
    } finally {
      this.isWritingDiary = false;
    }
  }

  private async runContextCompression(trigger: string): Promise<void> {
    this.isCompressing = true;
    console.log(`[Memory] Running event-driven context compression (trigger=${trigger})...`);
    try {
      const messages = [
        { role: 'system' as const, content: buildCompressSystemPrompt() },
        { role: 'user' as const, content: buildCompressUserPrompt(this.memory.data) },
      ];
      const res = await this.llm.completeJsonWithRaw<CompressionResult>(this.config.chatModel, messages, {
        maxTokens: 420,
        temperature: 0.3,
      });
      if (res) {
        this.metrics.recordLlmCall('compress', trigger, res.usage.cacheHit, res.usage.cacheMiss, res.usage.output);
        if (typeof res.parsed.digest === 'string') {
          const coreNotes = Array.isArray(res.parsed.coreNotes) ? res.parsed.coreNotes : this.memory.data.notes.slice(-8);
          this.memory.applyCompression(res.parsed.digest, coreNotes);
          console.log(`[Memory] Compressed! digest="${this.memory.data.compressedDigest}" notes=${this.memory.data.notes.length}`);
        }
      } else {
        this.memory.applyCompression(this.memory.data.compressedDigest, this.memory.data.notes.slice(-8));
      }
      this.resetSession(`context compressed (${trigger})`);
    } finally {
      this.isCompressing = false;
    }
  }

  private async runStrategicPlanner(trigger: string, force: boolean): Promise<void> {
    if (this.isSleeping) return;
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self) return;
    if (this.isPlanning && !force) return;

    this.isPlanning = true;
    this.lastPlanAt = Date.now();
    console.log(`[Planner] Running milestone strategic planning (trigger=${trigger}) with ${this.config.reasonerModel}...`);

    try {
      const outlines = this.diary.formatOutlinesForPrompt(15);
      const messages = [
        { role: 'system' as const, content: buildPlannerSystemPrompt(this.config) },
        { role: 'user' as const, content: buildPlannerUserPrompt(state, this.memory.data, outlines) },
      ];

      const res = await this.llm.completeJsonWithRaw<StrategicPlan>(this.config.reasonerModel, messages, {
        maxTokens: 1400,
      });

      if (res) {
        this.metrics.recordLlmCall('planner', trigger, res.usage.cacheHit, res.usage.cacheMiss, res.usage.output);
        if (res.parsed.summary && Array.isArray(res.parsed.steps) && res.parsed.steps.length > 0) {
          this.memory.updatePlan(res.parsed);
          console.log(`[Planner] Updated plan: ${res.parsed.summary} | Steps: ${res.parsed.steps.join(' -> ')}`);
        }
      }
    } finally {
      this.isPlanning = false;
    }
  }
}
