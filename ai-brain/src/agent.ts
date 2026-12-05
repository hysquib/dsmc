import type { AppConfig } from './config.js';
import { BridgeClient } from './bridgeClient.js';
import { DeepSeekClient } from './deepseekClient.js';
import { DiaryStore } from './diary.js';
import { MemoryStore } from './memory.js';
import {
  buildCompressSystemPrompt,
  buildCompressUserPrompt,
  buildDiarySystemPrompt,
  buildDiaryUserPrompt,
  buildPlannerSystemPrompt,
  buildPlannerUserPrompt,
  buildTacticalSystemPrompt,
  buildTacticalUserPrompt,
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

export class AutonomousAgent {
  private readonly bridge: BridgeClient;
  private readonly llm: DeepSeekClient;
  private readonly memory: MemoryStore;
  private readonly diary: DiaryStore;

  private latestState: WorldState | null = null;
  private isThinking = false;
  private isPlanning = false;
  private isWritingDiary = false;
  private isCompressing = false;
  private pendingTrigger: string | null = null;

  private lastDecisionAt = 0;
  private lastPlanAt = 0;
  private lastChatSentAt = 0;
  private lastReflexAt = 0;
  private currentActionBusy = false;
  private hadActivitySinceDiary = false;

  // On-demand recalled diary (auto-expires after 2 tactical turns to keep context lean)
  private recalledDiaryText: string | null = null;
  private recalledDiaryTtl = 0;

  private loopTimer: NodeJS.Timeout | null = null;

  constructor(private readonly config: AppConfig) {
    this.memory = new MemoryStore(config.memoryPath);
    this.diary = new DiaryStore(config.memoryPath);
    this.llm = new DeepSeekClient(config);
    this.bridge = new BridgeClient(
      config.bridgeWsUrl,
      (msg) => this.handleBridgeMessage(msg),
      () => console.log('[Agent] Bridge ready, waiting for world state...'),
    );
  }

  public start(): void {
    console.log(`[Agent] Starting autonomous whale-girl DeepSeek (${this.config.botUsername})...`);
    console.log(`[Agent] Models: tactical=${this.config.chatModel}, planner=${this.config.reasonerModel}`);
    console.log(
      `[Agent] Token-saving timers: diary every ${Math.round(this.config.diaryIntervalMs / 60000)}m, ` +
      `compress every ${Math.round(this.config.compressIntervalMs / 60000)}m`,
    );
    this.bridge.connect();

    // Heartbeat loop ensures true autonomy without needing player chat to trigger!
    this.loopTimer = setInterval(() => this.onHeartbeat(), 2000);
  }

  public stop(): void {
    if (this.loopTimer) clearInterval(this.loopTimer);
    this.bridge.close();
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

    // Layer 1: 0-token Survival Reflex Layer
    this.runReflexes(state);

    // First time entering world with no recent decision -> start acting immediately
    if (this.lastDecisionAt === 0 && state.self.alive) {
      this.scheduleDecision('刚进入服务器世界，开始自主生存冒险');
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

    // Critical low HP + close hostile -> flee immediately
    if (self.health <= 8 && nearbyHostile && !self.currentAction.startsWith('flee')) {
      console.log(`[Reflex] Low HP (${self.health}) near ${nearbyHostile.name}! Fleeing immediately.`);
      this.lastReflexAt = now;
      this.bridge.sendAction('flee', {
        fromX: nearbyHostile.x,
        fromZ: nearbyHostile.z,
        distance: 18,
      });
      this.scheduleDecision(`紧急危急：血量仅剩${self.health}，附近有${nearbyHostile.name}，已先触发逃跑`);
      return;
    }

    // Hungry + has food + not currently eating or fleeing -> eat immediately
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

    this.memory.addChat(ev.sender || '服务器', text);
    this.hadActivitySinceDiary = true;
    console.log(`[Chat] ${ev.sender || 'Game'}: ${text}`);

    if (ev.subtype === 'player_chat' || text.includes('<')) {
      this.scheduleDecision(`收到玩家聊天消息: ${ev.sender ? `${ev.sender}: ` : ''}${text}`);
    }
  }

  private onActionResult(ev: ActionResultEvent): void {
    if (ev.action === 'chat') return;

    console.log(`[ActionResult] ${ev.action} -> ${ev.status}: ${ev.detail}`);
    this.currentActionBusy = false;
    this.hadActivitySinceDiary = true;
    this.memory.attachResultToLastHistory(`${ev.status}: ${ev.detail}`);

    this.scheduleDecision(`上一步动作 ${ev.action} 结束(${ev.status}: ${ev.detail})，决定下一步`);
  }

  private onGameEvent(ev: GameEvent): void {
    console.log(`[GameEvent] ${ev.event}`, ev.amount ?? '');
    if (ev.event === 'joined') {
      this.bridge.requestState();
    } else if (ev.event === 'damaged') {
      this.hadActivitySinceDiary = true;
      this.scheduleDecision(`刚刚受到伤害(-${ev.amount ?? '?'} HP，当前剩余 ${ev.health ?? '?'} HP)`);
    } else if (ev.event === 'death') {
      this.memory.data.deathCount += 1;
      this.memory.addNote(`不幸阵亡了（累计第${this.memory.data.deathCount}次），下次要更小心！`);
      this.currentActionBusy = false;
      this.hadActivitySinceDiary = true;
    } else if (ev.event === 'respawn') {
      this.bridge.requestState();
      this.scheduleDecision('刚刚复活重生，需要重新整理状态和物资');
      void this.runStrategicPlanner(true);
    }
  }

  private onHeartbeat(): void {
    if (!this.bridge.isConnected()) return;
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self || !state.self.alive) return;

    const now = Date.now();

    // 1. Hourly local diary summarization (keeps full text on disk, only outline in prompt)
    if (
      !this.isWritingDiary &&
      this.hadActivitySinceDiary &&
      now - this.memory.data.lastDiaryAt >= this.config.diaryIntervalMs
    ) {
      void this.runDiarySummary();
    }

    // 2. 2-hour working context compression (keeps prompt tokens flat forever)
    if (
      !this.isCompressing &&
      now - this.memory.data.lastCompressAt >= this.config.compressIntervalMs
    ) {
      void this.runContextCompression();
    }

    // 3. Periodic strategic planning with deepseek-reasoner
    if (
      !this.isPlanning &&
      (this.lastPlanAt === 0
        ? now - this.lastDecisionAt > 20000 && this.lastDecisionAt > 0
        : now - this.lastPlanAt >= this.config.plannerIntervalMs)
    ) {
      void this.runStrategicPlanner(false);
    }

    // 4. Autonomous tactical check-in
    const elapsed = now - this.lastDecisionAt;
    const neededInterval = this.currentActionBusy
      ? this.config.busyCheckIntervalMs
      : this.config.decisionIntervalMs;

    if (!this.isThinking && elapsed >= neededInterval) {
      const reason = this.currentActionBusy
        ? `定期巡检（当前仍在执行 ${state.self.currentAction}，可继续或调整）`
        : '当前空闲，自主决定下一步生存行动';
      this.scheduleDecision(reason);
    }
  }

  private scheduleDecision(reason: string): void {
    if (this.isThinking) {
      this.pendingTrigger = reason;
      return;
    }
    void this.runTacticalDecision(reason);
  }

  private loadRecalledDiary(query: string): boolean {
    const found = this.diary.readEntry(query);
    if (!found) {
      console.log(`[Diary] Recall miss for query="${query}"`);
      return false;
    }
    this.recalledDiaryText = found.content;
    this.recalledDiaryTtl = 2; // Keep in context for next 2 turns, then auto-release
    console.log(`[Diary] Recalled ${found.outline.id} (${found.outline.title}) into temporary context.`);
    return true;
  }

  private async runTacticalDecision(reason: string): Promise<void> {
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self || !state.self.alive) return;

    this.isThinking = true;
    this.lastDecisionAt = Date.now();

    try {
      const outlines = this.diary.formatOutlinesForPrompt(15);
      const messages = [
        { role: 'system' as const, content: buildTacticalSystemPrompt(this.config) },
        {
          role: 'user' as const,
          content: buildTacticalUserPrompt(
            state,
            this.memory.data,
            reason,
            outlines,
            this.recalledDiaryText,
          ),
        },
      ];

      // Auto-expire temporary recalled diary after it has been seen
      if (this.recalledDiaryTtl > 0) {
        this.recalledDiaryTtl -= 1;
        if (this.recalledDiaryTtl === 0) {
          this.recalledDiaryText = null;
        }
      }

      const decision = await this.llm.completeJson<TacticalDecision>(this.config.chatModel, messages, {
        maxTokens: 420,
        temperature: 0.75,
      });

      if (!decision || !decision.action) {
        console.warn('[Agent] No valid tactical decision returned.');
        return;
      }

      this.hadActivitySinceDiary = true;
      console.log(`[DeepSeek] thought="${decision.thought}" action=${decision.action} params=${JSON.stringify(decision.params ?? {})}`);

      if (decision.memoryNote) {
        this.memory.addNote(decision.memoryNote);
      }

      // Optional non-blocking diary recall for next turn
      if (decision.recallDiary && decision.recallDiary.trim().length > 0) {
        this.loadRecalledDiary(decision.recallDiary);
      }

      // Optional natural public chat (with anti-spam cooldown & strict no-command guard)
      if (decision.chat && decision.chat.trim().length > 0) {
        const cleanChat = decision.chat.trim();
        const isReplyingToPlayer = reason.startsWith('收到玩家聊天消息');
        const now = Date.now();
        if (!cleanChat.startsWith('/') && (isReplyingToPlayer || now - this.lastChatSentAt >= this.config.chatCooldownMs)) {
          this.bridge.sendChat(cleanChat);
          this.memory.addChat(this.config.botUsername, cleanChat);
          this.lastChatSentAt = now;
          console.log(`[Chat Out] ${cleanChat}`);
        }
      }

      const actionName = decision.action.trim();
      const params = decision.params ?? {};

      // Local-only action: recall_diary (does not need to go to mc-client)
      if (actionName === 'recall_diary') {
        const query = String(params.query ?? decision.recallDiary ?? '').trim();
        const ok = query ? this.loadRecalledDiary(query) : false;
        this.memory.addHistory(decision.thought || '', `recall_diary(${query})`);
        this.memory.attachResultToLastHistory(ok ? 'loaded into context' : 'not found');
        if (ok) {
          this.pendingTrigger = `已调取日记 ${query} 的完整内容，请结合回忆决定下一步`;
        }
        return;
      }

      // Dispatch real-player survival action
      this.memory.addHistory(decision.thought || '', `${actionName}(${JSON.stringify(params)})`);
      this.currentActionBusy = actionName !== 'idle' && actionName !== 'stop';
      this.bridge.sendAction(actionName, params);
    } finally {
      this.isThinking = false;
      if (this.pendingTrigger) {
        const next = this.pendingTrigger;
        this.pendingTrigger = null;
        setTimeout(() => this.scheduleDecision(next), 1200);
      }
    }
  }

  private async runDiarySummary(): Promise<void> {
    this.isWritingDiary = true;
    console.log('[Diary] Writing hourly local survival diary...');
    try {
      const messages = [
        { role: 'system' as const, content: buildDiarySystemPrompt(this.config) },
        { role: 'user' as const, content: buildDiaryUserPrompt(this.latestState, this.memory.data) },
      ];
      const draft = await this.llm.completeJson<DiaryDraft>(this.config.chatModel, messages, {
        maxTokens: 500,
        temperature: 0.7,
      });
      if (draft && draft.title && draft.content) {
        const outline = this.diary.writeEntry(
          draft.title,
          Array.isArray(draft.keywords) ? draft.keywords : [],
          draft.content,
        );
        this.memory.markDiarySaved();
        this.hadActivitySinceDiary = false;
        console.log(`[Diary] Saved ${outline.id}: ${outline.title} -> ${outline.file}`);
      } else {
        // Avoid retry storm if API failed; back off via timestamp
        this.memory.markDiarySaved();
      }
    } finally {
      this.isWritingDiary = false;
    }
  }

  private async runContextCompression(): Promise<void> {
    this.isCompressing = true;
    console.log('[Memory] Running 2-hour context compression to save tokens...');
    try {
      const messages = [
        { role: 'system' as const, content: buildCompressSystemPrompt() },
        { role: 'user' as const, content: buildCompressUserPrompt(this.memory.data) },
      ];
      const result = await this.llm.completeJson<CompressionResult>(this.config.chatModel, messages, {
        maxTokens: 450,
        temperature: 0.3,
      });
      if (result && typeof result.digest === 'string') {
        const coreNotes = Array.isArray(result.coreNotes) ? result.coreNotes : this.memory.data.notes.slice(-8);
        this.memory.applyCompression(result.digest, coreNotes);
        console.log(`[Memory] Compressed! digest="${this.memory.data.compressedDigest}" notes=${this.memory.data.notes.length}`);
      } else {
        // Fallback local trim even if API call fails
        this.memory.applyCompression(this.memory.data.compressedDigest, this.memory.data.notes.slice(-8));
      }
    } finally {
      this.isCompressing = false;
    }
  }

  private async runStrategicPlanner(force: boolean): Promise<void> {
    const state = this.latestState;
    if (!state || !state.inWorld || !state.self) return;
    if (this.isPlanning && !force) return;

    this.isPlanning = true;
    this.lastPlanAt = Date.now();
    console.log(`[Planner] Running long-term survival planning with ${this.config.reasonerModel}...`);

    try {
      const outlines = this.diary.formatOutlinesForPrompt(15);
      const messages = [
        { role: 'system' as const, content: buildPlannerSystemPrompt(this.config) },
        { role: 'user' as const, content: buildPlannerUserPrompt(state, this.memory.data, outlines) },
      ];

      const plan = await this.llm.completeJson<StrategicPlan>(this.config.reasonerModel, messages, {
        maxTokens: 1400,
      });

      if (plan && plan.summary && Array.isArray(plan.steps) && plan.steps.length > 0) {
        this.memory.updatePlan(plan);
        console.log(`[Planner] Updated plan: ${plan.summary} | Steps: ${plan.steps.join(' -> ')}`);
      }
    } finally {
      this.isPlanning = false;
    }
  }
}
