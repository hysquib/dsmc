import type { AppConfig } from './config.js';
import { BridgeClient } from './bridgeClient.js';
import { DeepSeekClient, type ChatMessage, type CompletionWithRaw } from './deepseekClient.js';
import { DiaryStore, type DiaryFullEntry } from './diary.js';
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

export type BotControlState = 'online' | 'rest' | 'offline';

export interface BotTelemetrySnapshot {
  reportedState: 'online' | 'rest' | 'offline' | 'starting';
  inWorld: boolean;
  isSleeping: boolean;
  currentGoal: string;
  positionText: string;
  health: number | null;
  food: number | null;
}

const PLAYER_JOIN_RE = /(?:joined the game|加入了游戏|进入游戏|上线了)/i;
const STALE_SELF_GOAL_MS = 15 * 60 * 1000;
const STALE_PLAYER_GOAL_MS = 25 * 60 * 1000;
const COALESCE_WINDOW_MS = 850;

export interface BridgeLike {
  connect(): void;
  close(): void;
  isConnected(): boolean;
  requestState(): void;
  sendAction(action: string, params?: Record<string, unknown>): string;
  sendChat(message: string): void;
}

export interface LlmLike {
  completeJsonWithRaw<T>(
    model: string,
    messages: ChatMessage[],
    options?: { maxTokens?: number; temperature?: number; useJsonFormat?: boolean },
  ): Promise<CompletionWithRaw<T> | null>;
}

interface QueuedEvent {
  tag: string;
  category: string;
  priority: number; // 3=danger/reflex, 2=player_direct/flowerstone, 1=action_issue, 0=normal
  count: number;
}

export class AutonomousAgent {
  public readonly bridge: BridgeLike;
  public readonly llm: LlmLike;
  public readonly memory: MemoryStore;
  public readonly diary: DiaryStore;
  public readonly metrics: MetricsTracker;
  public onDiaryWritten?: (entry: DiaryFullEntry) => void;

  private latestState: WorldState | null = null;
  private isThinking = false;
  private isPlanning = false;
  private isWritingDiary = false;
  private isCompressing = false;
  private adminMode: BotControlState = 'online';

  // P0: Escape/reflex protection via monotonically increasing decision epoch
  private decisionEpoch = 0;
  private activeActionId: string | null = null;
  private activeActionKind: 'none' | 'tactical' | 'reflex_flee' | 'reflex_eat' = 'none';
  private interruptedActionId: string | null = null;

  // Priority-ordered coalescing queue (keeps danger & direct shout first, merges duplicates)
  private pendingEvents: Map<string, QueuedEvent> = new Map();
  private coalesceTimer: NodeJS.Timeout | null = null;
  private lastPlayerChatReceivedAt: number | null = null;

  private lastDecisionAt = 0;
  private lastPlanAt = 0;
  private lastChatSentAt = 0;
  private lastReflexAt = 0;
  private lastSpawnEscapeAt = 0;
  public currentActionBusy = false;
  private consecutiveIdleCount = 0;
  private consecutiveFailureCount = 0;
  private recentFailureSignatures: Map<string, number> = new Map();

  // Event-driven notable activity counters
  private notableEventScore = 0;
  private lastIsDay: boolean | null = null;
  private lastDayPhase: string | null = null;

  // Sleep/rest mode: 0 token consumption after 30m with no active goal & no player interaction
  private isSleeping = false;
  private lastGoalOrInteractionAt = Date.now();

  // Append-only multi-turn KV-cache session + delta baseline
  private sessionMessages: ChatMessage[] = [];
  private sessionTurnCount = 0;
  private lastBaseline: SnapshotBaseline | null = null;
  private unreadChatBuffer: string[] = [];

  // On-demand recalled diary
  private recalledDiaryText: string | null = null;

  private loopTimer: NodeJS.Timeout | null = null;

  constructor(
    private readonly config: AppConfig,
    deps?: { bridge?: BridgeLike; llm?: LlmLike },
  ) {
    this.memory = new MemoryStore(config.memoryPath);
    this.diary = new DiaryStore(config.memoryPath);
    this.metrics = new MetricsTracker(config.memoryPath);
    this.llm = deps?.llm ?? new DeepSeekClient(config);
    this.bridge =
      deps?.bridge ??
      new BridgeClient(
        config.bridgeWsUrl,
        (msg) => this.handleBridgeMessage(msg),
        () => console.log('[Agent] Bridge ready, waiting for world state...'),
      );
  }

  public start(): void {
    console.log(`[Agent] Starting event-driven whale-girl DeepSeek (${this.config.botUsername})...`);
    console.log(`[Agent] Models: tactical=${this.config.chatModel}, planner=${this.config.reasonerModel}`);
    console.log(
      `[Agent] Mode: event-driven + epoch-guarded reflexes + actionId-tracking + ` +
      `true-delta KV(${this.config.sessionMaxTurns}t) + idleSleep(${Math.round(this.config.idleSleepMs / 60000)}m)`,
    );
    if (this.adminMode !== 'offline') {
      this.bridge.connect();
    }
    this.loopTimer = setInterval(() => this.onHeartbeat(), 3000);
  }

  public stop(): void {
    if (this.loopTimer) clearInterval(this.loopTimer);
    if (this.coalesceTimer) clearTimeout(this.coalesceTimer);
    this.metrics.flushHourlySummary();
    this.bridge.close();
  }

  public getAdminMode(): BotControlState {
    return this.adminMode;
  }

  public getTelemetrySnapshot(): BotTelemetrySnapshot {
    const inWorld = Boolean(this.latestState?.inWorld && this.latestState?.self);
    const self = this.latestState?.self;
    let reportedState: BotTelemetrySnapshot['reportedState'] = 'starting';
    if (this.adminMode === 'offline') {
      reportedState = 'offline';
    } else if (this.adminMode === 'rest' || this.isSleeping) {
      reportedState = 'rest';
    } else if (inWorld) {
      reportedState = 'online';
    } else {
      reportedState = 'starting';
    }
    const positionText =
      self?.pos && Number.isFinite(self.pos.x) && Number.isFinite(self.pos.y) && Number.isFinite(self.pos.z)
        ? `${Math.round(self.pos.x)}, ${Math.round(self.pos.y)}, ${Math.round(self.pos.z)}${self.dimension ? ` (${self.dimension})` : ''}`
        : '';
    return {
      reportedState,
      inWorld,
      isSleeping: this.isSleeping || this.adminMode === 'rest',
      currentGoal: this.memory.data.currentGoal?.title ?? '',
      positionText,
      health: self && Number.isFinite(self.health) ? self.health : null,
      food: self && Number.isFinite(self.food) ? self.food : null,
    };
  }

  public async setAdminMode(mode: BotControlState): Promise<void> {
    if (this.adminMode === mode) {
      if (mode !== 'offline' && !this.bridge.isConnected()) {
        this.bridge.connect();
      }
      return;
    }

    const prev = this.adminMode;
    this.adminMode = mode;
    console.log(`[AdminControl] Mode transition: ${prev} -> ${mode}`);

    if (mode === 'offline') {
      this.decisionEpoch += 1;
      this.isSleeping = true;
      this.currentActionBusy = false;
      this.activeActionId = null;
      this.activeActionKind = 'none';
      this.pendingEvents.clear();
      if (this.coalesceTimer) {
        clearTimeout(this.coalesceTimer);
        this.coalesceTimer = null;
      }
      if (this.bridge.isConnected() && this.latestState?.inWorld) {
        this.bridge.sendAction('stop', {});
        this.bridge.sendChat('管理员喊我先下线休息啦，下次上线再一起玩呀~');
      }
      if (this.notableEventScore >= 3 && !this.isWritingDiary) {
        await this.runDiarySummary('before_offline');
      }
      this.resetSession('entering admin offline mode');
      this.latestState = null;
      this.bridge.close();
      return;
    }

    if (mode === 'rest') {
      this.bridge.connect();
      await this.enterSleepMode('admin_rest');
      return;
    }

    // mode === 'online'
    this.bridge.connect();
    if (this.isSleeping) {
      this.wakeUp('管理员通知上线', 'admin_wake', true);
    }
  }

  public getActiveActionId(): string | null {
    return this.activeActionId;
  }

  public getDecisionEpoch(): number {
    return this.decisionEpoch;
  }

  private isReflexFleeing(): boolean {
    return this.activeActionKind === 'reflex_flee';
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
        content: '{"thought":"明白啦，我会记住当前目标和大纲，按事件自主行动！","chat":"","action":"keep_current","params":{}}',
      },
    ];
    this.sessionTurnCount = 0;
    this.lastBaseline = null;
  }

  private async enterSleepMode(reason: 'idle' | 'admin_rest' = 'idle'): Promise<void> {
    if (this.isSleeping) return;
    this.isSleeping = true;
    this.decisionEpoch += 1;
    this.currentActionBusy = false;
    this.activeActionId = null;
    this.activeActionKind = 'none';
    this.pendingEvents.clear();
    if (this.coalesceTimer) {
      clearTimeout(this.coalesceTimer);
      this.coalesceTimer = null;
    }

    if (this.notableEventScore >= 3 && !this.isWritingDiary) {
      await this.runDiarySummary(reason === 'admin_rest' ? 'before_admin_rest' : 'before_sleep');
      if (!this.isCompressing) {
        await this.runContextCompression(reason === 'admin_rest' ? 'before_admin_rest' : 'before_sleep');
      }
    }

    this.resetSession(reason === 'admin_rest' ? 'entering admin rest mode' : 'entering sleep mode');
    if (this.bridge.isConnected()) {
      this.bridge.sendAction('stop', {});
      this.bridge.sendChat(
        reason === 'admin_rest'
          ? '收到管理员安排，先乖乖趴着休息省电一会儿，等喊我再继续冒险~'
          : '呼啊…忙完啦也没人陪小鲸鱼玩，先趴着打个盹，有小伙伴上线再叫我呀~',
      );
    }
    console.log(
      reason === 'admin_rest'
        ? '[Sleep] Admin requested rest mode. Entering 0-token rest mode (auto-wake disabled).'
        : '[Sleep] No active goal or player interaction for 30m. Entering 0-token sleep mode.',
    );
  }

  private wakeUp(reason: string, category: string, forceAdmin = false): void {
    if (!forceAdmin && this.adminMode !== 'online') {
      return;
    }
    this.lastGoalOrInteractionAt = Date.now();
    this.consecutiveIdleCount = 0;
    if (!this.isSleeping) return;
    this.isSleeping = false;
    this.resetSession('waking up from sleep');
    console.log(`[Sleep] Waking up! Reason: ${reason}`);
    if (this.bridge.isConnected() && this.latestState?.inWorld) {
      this.queueEvent(`唤醒:${reason}`, category, 2, true);
    }
  }

  /**
   * Priority-ordered coalescing queue:
   * - Priority 3: danger / reflex escape
   * - Priority 2: direct player call / flowerstone TP request / wake
   * - Priority 1: action failure / stuck / timeout
   * - Priority 0: normal action completion / ambient chat / idle
   * Identical tags merge with counts (e.g. "玩家聊天 x2"), and highest-priority events ALWAYS survive truncation!
   */
  private queueEvent(tag: string, category: string, priority: number, urgent = false): void {
    if (this.isSleeping || this.adminMode !== 'online') return;
    const existing = this.pendingEvents.get(tag);
    if (existing) {
      existing.count += 1;
      if (priority > existing.priority) {
        existing.priority = priority;
        existing.category = category;
      }
    } else {
      this.pendingEvents.set(tag, { tag, category, priority, count: 1 });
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
    if (this.isSleeping || this.adminMode !== 'online' || this.isThinking || this.pendingEvents.size === 0) return;

    // Sort by descending priority so danger / direct player shout / failures are NEVER dropped
    const sorted = Array.from(this.pendingEvents.values()).sort((a, b) => b.priority - a.priority);
    const top = sorted.slice(0, 4);
    const summary = top.map((e) => (e.count > 1 ? `${e.tag}x${e.count}` : e.tag)).join(' + ');
    const primaryCategory = top[0].category;
    this.pendingEvents.clear();

    void this.runTacticalDecision(summary, primaryCategory);
  }

  public handleBridgeMessage(msg: BridgeMessage): void {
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

    this.memory.observeLandmarks(state);

    if (this.lastIsDay !== null && this.lastIsDay !== state.self.isDay) {
      const phase = state.self.isDay ? '天亮了' : '天黑了';
      this.notableEventScore += 1;
      if (!this.isSleeping && !this.currentActionBusy) {
        this.queueEvent(phase, 'day_cycle', 0, false);
      }
      if (!this.isSleeping) {
        this.maybeRunEventDrivenMaintenance('day_cycle');
      }
    }
    this.lastIsDay = state.self.isDay;

    const curPhase = state.self.dayPhase ?? null;
    if (
      this.lastDayPhase !== null &&
      curPhase === '傍晚快天黑' &&
      this.lastDayPhase !== '傍晚快天黑' &&
      !this.isSleeping &&
      !this.currentActionBusy
    ) {
      this.queueEvent('傍晚快天黑了', 'day_cycle', 0, false);
    }
    this.lastDayPhase = curPhase;

    // Layer 1: 0-token Survival Reflex Layer (always active even while sleeping!)
    this.runReflexes(state);

    const nearbyPlayer = (state.nearbyEntities ?? []).find((e) => e.category === 'player');
    if (nearbyPlayer) {
      if (this.isSleeping) {
        this.wakeUp(`附近有玩家${nearbyPlayer.name}`, 'player_nearby');
        return;
      }
      this.lastGoalOrInteractionAt = Date.now();
    }

    if (this.isSleeping) return;

    if (this.lastDecisionAt === 0 && state.self.alive && this.activeActionKind === 'none') {
      this.lastGoalOrInteractionAt = Date.now();
      this.queueEvent('刚进入服务器', 'join', 1, true);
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

    // P0: Emergency flee — bump decisionEpoch so any in-flight stale LLM response is discarded!
    if (self.health <= 8 && nearbyHostile && this.activeActionKind !== 'reflex_flee') {
      console.log(`[Reflex] Low HP (${self.health}) near ${nearbyHostile.name}! Fleeing immediately (epoch++).`);
      this.lastReflexAt = now;
      this.decisionEpoch += 1;
      if (this.activeActionId) {
        this.interruptedActionId = this.activeActionId;
      }
      if (this.memory.data.currentGoal && this.memory.data.currentGoal.status === 'active') {
        this.memory.applyGoalUpdate({
          status: 'pause',
          progress: `遇${nearbyHostile.name}先逃跑，原进度:${this.memory.data.currentGoal.progress}`,
        });
      }
      const fleeId = this.bridge.sendAction('flee', {
        fromX: nearbyHostile.x,
        fromZ: nearbyHostile.z,
        distance: 18,
      });
      this.activeActionId = fleeId;
      this.activeActionKind = 'reflex_flee';
      this.currentActionBusy = true;
      this.memory.addHistory(`残血(${self.health})遇${nearbyHostile.name}，本能逃跑`, 'reflex:flee', fleeId);
      return;
    }

    const hasFood = (state.inventory ?? []).some(
      (i) => i.isFood && !i.id.includes('rotten_flesh') && !i.id.includes('spider_eye'),
    );
    if (self.food <= 12 && hasFood && this.activeActionKind !== 'reflex_flee' && this.activeActionKind !== 'reflex_eat') {
      console.log(`[Reflex] Hungry (food=${self.food}), eating food automatically.`);
      this.lastReflexAt = now;
      this.decisionEpoch += 1;
      if (this.activeActionId) {
        this.interruptedActionId = this.activeActionId;
      }
      const eatId = this.bridge.sendAction('eat_food', {});
      this.activeActionId = eatId;
      this.activeActionKind = 'reflex_eat';
      this.currentActionBusy = true;
      this.memory.addHistory(`饱食度(${self.food})偏低，先干饭`, 'reflex:eat_food', eatId);
    }
  }

  private onChatEvent(ev: ChatEvent): void {
    const text = ev.message.trim();
    if (!text) return;

    const lowerBot = this.config.botUsername.toLowerCase();
    if (ev.sender && ev.sender.toLowerCase() === lowerBot) return;
    if (text.toLowerCase().startsWith(`<${lowerBot}>`)) return;

    if (ev.subtype === 'game_message' && PLAYER_JOIN_RE.test(text) && !text.toLowerCase().includes(lowerBot)) {
      this.memory.addChat('服务器', text);
      this.unreadChatBuffer.push(`[系统] ${text}`);
      this.lastGoalOrInteractionAt = Date.now();
      this.notableEventScore += 1;
      console.log(`[Server] Player joined detected: ${text}`);
      if (this.isSleeping) {
        this.wakeUp('有玩家上线', 'player_join');
      } else {
        this.queueEvent('玩家上线', 'player_join', 1, false);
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
      const recentlySpoke = Date.now() - this.lastChatSentAt < 25000;
      const isDirectCall =
        text.toLowerCase().includes(lowerBot) ||
        text.includes('鲸鱼') ||
        text.includes('大白饭') ||
        recentlySpoke;

      if (this.isSleeping) {
        this.wakeUp('玩家聊天', isDirectCall ? 'player_direct' : 'player_chat');
      } else if (isDirectCall) {
        this.queueEvent('玩家直接喊话', 'player_direct', 2, true);
      } else {
        // Ambient player-to-player chatter: coalesce gently and respect chat cooldown
        this.queueEvent('公屏闲聊', 'player_chat', 0, false);
      }
    }
  }

  private onActionResult(ev: ActionResultEvent): void {
    if (ev.action === 'chat' || ev.action === 'stop') return;

    const isCurrent = this.activeActionId !== null && ev.actionId === this.activeActionId;
    const wasInterruptedByReflex =
      ev.status === 'cancelled' && this.interruptedActionId !== null && ev.actionId === this.interruptedActionId;

    const formattedResult = wasInterruptedByReflex
      ? `interrupted_by_reflex: ${ev.detail}`
      : `${ev.status}: ${ev.detail}`;

    // P1: Attribute receipt strictly by actionId so stale cancellations never overwrite the new action's history!
    this.memory.attachResultByActionId(ev.actionId, formattedResult);
    console.log(`[ActionResult] id=${ev.actionId} current=${isCurrent} ${ev.action} -> ${formattedResult}`);

    if (wasInterruptedByReflex) {
      this.interruptedActionId = null;
    }

    // Only the CURRENT active action's receipt is allowed to clear currentActionBusy!
    if (!isCurrent) {
      return;
    }

    const finishedKind = this.activeActionKind;
    this.activeActionId = null;
    this.activeActionKind = 'none';
    this.currentActionBusy = false;

    // Reflex escape completed -> resume paused goal / evaluate post-escape state!
    if (finishedKind === 'reflex_flee') {
      if (this.memory.data.currentGoal && this.memory.data.currentGoal.status === 'paused') {
        this.memory.applyGoalUpdate({ status: 'resume' });
      }
      if (!this.isSleeping) {
        this.queueEvent(`脱险完成(${ev.status})，评估当前位置并继续原目标`, 'danger', 3, true);
      }
      return;
    }

    if (finishedKind === 'reflex_eat') {
      if (!this.isSleeping) {
        this.queueEvent(`干饭完成(${ev.detail.slice(0, 30)})`, 'action_done', 0, false);
      }
      return;
    }

    if (ev.status === 'completed' && ev.action !== 'idle') {
      this.notableEventScore += 1;
      this.consecutiveIdleCount = 0;
      this.consecutiveFailureCount = 0;
    }

    if (!this.isSleeping && ev.detail.includes('SPAWN_PROTECTED') && Date.now() - this.lastSpawnEscapeAt > 20000) {
      console.log('[Reflex] Spawn protection detected! Auto-exploring 30m AWAY_SPAWN before next LLM call.');
      this.lastSpawnEscapeAt = Date.now();
      const escId = this.bridge.sendAction('explore', { direction: 'AWAY_SPAWN', distance: 30 });
      this.activeActionId = escId;
      this.activeActionKind = 'tactical';
      this.currentActionBusy = true;
      this.memory.addHistory('出生点保护区无法破坏/放置，先自动走出保护区', 'auto:explore(AWAY_SPAWN,30)', escId);
      return;
    }

    if (this.isSleeping) return;

    const isFailure = ev.status === 'failed' || ev.status === 'stuck' || ev.status === 'timeout';
    if (isFailure) {
      this.consecutiveFailureCount += 1;
      const pos = this.latestState?.self?.pos;
      const sig = `${ev.action}|${ev.status}|${pos ? `${Math.round(pos.x / 4)},${Math.round(pos.z / 4)}` : ''}`;
      const repeatCount = (this.recentFailureSignatures.get(sig) ?? 0) + 1;
      this.recentFailureSignatures.set(sig, repeatCount);
      if (this.recentFailureSignatures.size > 20) {
        this.recentFailureSignatures.clear();
      }
      const hint = repeatCount >= 2 ? '(同位置重复失败，请换目标或换方向)' : '';
      this.queueEvent(
        `动作${ev.status}:${ev.action}(${ev.detail.slice(0, 36)})${hint}`,
        'action_issue',
        1,
        false,
      );
    } else {
      this.queueEvent(`动作完成:${ev.action}(${ev.detail.slice(0, 36)})`, 'action_done', 0, false);
    }
  }

  private onGameEvent(ev: GameEvent): void {
    console.log(`[GameEvent] ${ev.event}`, ev.amount ?? '');
    if (ev.event === 'joined') {
      this.bridge.requestState();
    } else if (ev.event === 'damaged') {
      this.notableEventScore += 1;
      if (!this.isSleeping && this.activeActionKind !== 'reflex_flee') {
        this.queueEvent(`受伤-${ev.amount ?? '?'}HP`, 'danger', 3, true);
      }
    } else if (ev.event === 'death') {
      this.memory.data.deathCount += 1;
      this.memory.addNote(`不幸阵亡了（累计第${this.memory.data.deathCount}次）`);
      this.currentActionBusy = false;
      this.activeActionId = null;
      this.activeActionKind = 'none';
      this.notableEventScore += 4;
    } else if (ev.event === 'respawn') {
      this.bridge.requestState();
      if (!this.isSleeping) {
        this.queueEvent('复活重生', 'respawn', 3, true);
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
        this.queueEvent(tag, 'flowerstone_request', 2, true);
      }
    }
  }

  private isGoalFresh(now: number): boolean {
    const g = this.memory.data.currentGoal;
    if (!g) return false;
    const maxStale = g.source === 'player' ? STALE_PLAYER_GOAL_MS : STALE_SELF_GOAL_MS;
    if (now - g.updatedAt > maxStale) {
      console.log(`[Goal] Goal "${g.title}" had no progress for ${Math.round((now - g.updatedAt) / 60000)}m; expiring goal cleanly.`);
      // P1: Expire stale goals (do NOT falsely mark them 'done'!)
      this.memory.applyGoalUpdate({ status: 'expire' });
      return false;
    }
    return true;
  }

  private maybeRunEventDrivenMaintenance(trigger: string): void {
    const now = Date.now();
    const diaryDue = now - this.memory.data.lastDiaryAt >= this.config.diaryIntervalMs;
    if (!this.isWritingDiary && diaryDue && this.notableEventScore >= 4) {
      void this.runDiarySummary(trigger).then(() => {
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
    if (this.adminMode !== 'online') return;
    if (!this.bridge.isConnected()) return;
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self || !state.self.alive) return;

    const now = Date.now();

    if (this.isGoalFresh(now)) {
      this.lastGoalOrInteractionAt = now;
    }

    if (
      !this.isSleeping &&
      this.memory.data.currentGoal === null &&
      now - this.lastGoalOrInteractionAt >= this.config.idleSleepMs
    ) {
      void this.enterSleepMode();
      return;
    }

    if (this.isSleeping) return;

    this.maybeRunEventDrivenMaintenance('notable_events');

    if (!this.isPlanning && this.lastPlanAt === 0 && this.lastDecisionAt > 0 && now - this.lastDecisionAt > 20000) {
      void this.runStrategicPlanner('initial', false);
    }

    if (!this.currentActionBusy && !this.isThinking && this.pendingEvents.size === 0) {
      const backoffMs = Math.min(
        60000,
        this.config.decisionIntervalMs * Math.pow(1.6, Math.min(this.consecutiveIdleCount, 4)),
      );
      if (now - this.lastDecisionAt >= backoffMs) {
        this.queueEvent('空闲自主决策', 'idle', 0, false);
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

    // Never override an active emergency flee!
    if (this.activeActionKind === 'reflex_flee') {
      console.log(`[Agent] Skipping tactical decision while reflex_flee is active.`);
      return;
    }

    this.isThinking = true;
    this.lastDecisionAt = Date.now();
    const myEpoch = this.decisionEpoch;

    try {
      if (this.sessionTurnCount >= this.config.sessionMaxTurns) {
        this.resetSession(`reached ${this.config.sessionMaxTurns} turns`);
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
        this.memory.data.landmarks,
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

      // P0: Guard against stale responses that arrived AFTER a reflex flee/eat bumped decisionEpoch!
      if (myEpoch !== this.decisionEpoch || this.isReflexFleeing() || this.isSleeping) {
        console.log(
          `[Agent] Discarded stale tactical decision "${result.parsed.action}" (epoch ${myEpoch} != ${this.decisionEpoch}, activeKind=${this.activeActionKind})`,
        );
        return;
      }

      this.sessionMessages.push(userMsg, { role: 'assistant', content: result.rawContent });
      this.sessionTurnCount += 1;
      this.lastBaseline = baseline;

      const decision = result.parsed;
      console.log(`[DeepSeek] (${triggerCategory}) thought="${decision.thought}" action=${decision.action} params=${JSON.stringify(decision.params ?? {})}`);

      if (decision.goalUpdate) {
        const goalLog = this.memory.applyGoalUpdate(decision.goalUpdate);
        if (goalLog) {
          console.log(`[Goal] ${goalLog}`);
          if (decision.goalUpdate.status === 'set' || decision.goalUpdate.status === 'progress' || decision.goalUpdate.status === 'resume') {
            this.lastGoalOrInteractionAt = Date.now();
          } else if (decision.goalUpdate.status === 'done') {
            this.notableEventScore += 3;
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

      // Only direct calls / player joins bypass chat cooldown; ambient chatter respects cooldown
      if (decision.chat && decision.chat.trim().length > 0) {
        const cleanChat = decision.chat.trim();
        const bypassCooldown = triggerCategory === 'player_direct' || triggerCategory === 'player_join' || triggerCategory === 'flowerstone_request';
        const now = Date.now();
        if (!cleanChat.startsWith('/') && (bypassCooldown || now - this.lastChatSentAt >= this.config.chatCooldownMs)) {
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

      // P1: keep_current lets her chat without interrupting her ongoing survival action!
      if (actionName === 'keep_current') {
        return;
      }

      if (actionName === 'recall_diary') {
        const query = String(params.query ?? decision.recallDiary ?? '').trim();
        const ok = query ? this.loadRecalledDiary(query) : false;
        this.memory.addHistory(decision.thought || '', `recall_diary(${query})`);
        this.memory.attachResultToLastHistory(ok ? 'loaded' : 'not found');
        if (ok) {
          this.queueEvent(`已调取日记:${query}`, 'diary_recall', 2, true);
        }
        return;
      }

      if (actionName === 'idle') {
        this.consecutiveIdleCount += 1;
      } else {
        this.consecutiveIdleCount = 0;
      }

      const actionId = this.bridge.sendAction(actionName, params);
      this.memory.addHistory(decision.thought || '', `${actionName}(${JSON.stringify(params)})`, actionId);
      if (actionName !== 'idle' && actionName !== 'stop' && !actionName.startsWith('fs_')) {
        this.activeActionId = actionId;
        this.activeActionKind = 'tactical';
        this.currentActionBusy = true;
      }
    } finally {
      this.isThinking = false;
      if (this.pendingEvents.size > 0 && !this.isSleeping && !this.isReflexFleeing()) {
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
          if (this.onDiaryWritten) {
            const fullEntry = this.diary.getEntryWithContentById(outline.id);
            if (fullEntry) {
              this.onDiaryWritten(fullEntry);
            }
          }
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
    if (this.isSleeping || this.adminMode !== 'online') return;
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
