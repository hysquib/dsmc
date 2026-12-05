import fs from 'node:fs';
import path from 'node:path';
import type { ActiveGoal, GoalUpdate, StrategicPlan, Vec3 } from './types.js';

export interface HistoryEntry {
  time: string;
  actionId?: string;
  thought: string;
  action: string;
  result?: string;
}

export interface ChatRecord {
  time: string;
  sender: string;
  message: string;
}

export interface PersistedMemory {
  plan: StrategicPlan;
  currentGoal: ActiveGoal | null;
  homePos: Vec3 | null;
  compressedDigest: string;
  notes: string[];
  recentHistory: HistoryEntry[];
  recentChat: ChatRecord[];
  deathCount: number;
  lastDiaryAt: number;
  lastCompressAt: number;
}

export class MemoryStore {
  private readonly filePath: string;
  public data: PersistedMemory;

  constructor(filePath: string) {
    this.filePath = filePath;
    this.data = this.load();
  }

  private load(): PersistedMemory {
    const now = Date.now();
    try {
      if (fs.existsSync(this.filePath)) {
        const raw = fs.readFileSync(this.filePath, 'utf-8');
        const parsed = JSON.parse(raw) as Partial<PersistedMemory>;
        return {
          plan: parsed.plan ?? {
            summary: '刚进入世界，先收集木头、制作基础工具并寻找食物，天黑前找个安全的地方过夜。',
            steps: ['收集原木并合成木板、工作台和木镐', '挖石头升级石镐石剑', '寻找动物或农作物准备大白饭/食物', '天黑前挖个临时庇护所或做床'],
          },
          currentGoal: parsed.currentGoal ?? null,
          homePos: parsed.homePos ?? null,
          compressedDigest: typeof parsed.compressedDigest === 'string' ? parsed.compressedDigest : '',
          notes: Array.isArray(parsed.notes) ? parsed.notes.slice(-20) : [],
          recentHistory: Array.isArray(parsed.recentHistory) ? parsed.recentHistory.slice(-12) : [],
          recentChat: Array.isArray(parsed.recentChat) ? parsed.recentChat.slice(-10) : [],
          deathCount: typeof parsed.deathCount === 'number' ? parsed.deathCount : 0,
          lastDiaryAt: typeof parsed.lastDiaryAt === 'number' ? parsed.lastDiaryAt : now,
          lastCompressAt: typeof parsed.lastCompressAt === 'number' ? parsed.lastCompressAt : now,
        };
      }
    } catch (err) {
      console.warn('[Memory] Failed to load memory file, starting fresh:', err);
    }

    return {
      plan: {
        summary: '刚进入世界，先收集木头、制作基础工具并寻找食物，天黑前找个安全的地方过夜。',
        steps: ['收集原木并合成木板、工作台和木镐', '挖石头升级石镐石剑', '寻找动物或农作物准备大白饭/食物', '天黑前挖个临时庇护所或做床'],
      },
      currentGoal: null,
      homePos: null,
      compressedDigest: '',
      notes: [],
      recentHistory: [],
      recentChat: [],
      deathCount: 0,
      lastDiaryAt: now,
      lastCompressAt: now,
    };
  }

  public save(): void {
    try {
      const dir = path.dirname(this.filePath);
      fs.mkdirSync(dir, { recursive: true });
      fs.writeFileSync(this.filePath, JSON.stringify(this.data, null, 2), 'utf-8');
    } catch (err) {
      console.warn('[Memory] Failed to save memory:', err);
    }
  }

  public addNote(note: string): void {
    const clean = note.trim().slice(0, 80);
    if (!clean) return;
    if (this.data.notes[this.data.notes.length - 1] === clean) return;
    this.data.notes.push(clean);
    if (this.data.notes.length > 20) {
      this.data.notes = this.data.notes.slice(-20);
    }
    this.save();
  }

  public addHistory(thought: string, action: string, actionId?: string): HistoryEntry {
    const entry: HistoryEntry = {
      time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      actionId,
      thought: thought.slice(0, 90),
      action: action.slice(0, 90),
    };
    this.data.recentHistory.push(entry);
    if (this.data.recentHistory.length > 12) {
      this.data.recentHistory = this.data.recentHistory.slice(-12);
    }
    this.save();
    return entry;
  }

  public attachResultByActionId(actionId: string | undefined, result: string): boolean {
    if (actionId) {
      for (let i = this.data.recentHistory.length - 1; i >= 0; i--) {
        if (this.data.recentHistory[i].actionId === actionId) {
          this.data.recentHistory[i].result = result.slice(0, 100);
          this.save();
          return true;
        }
      }
      return false;
    }
    const last = this.data.recentHistory[this.data.recentHistory.length - 1];
    if (last && !last.result) {
      last.result = result.slice(0, 100);
      this.save();
      return true;
    }
    return false;
  }

  public attachResultToLastHistory(result: string): void {
    this.attachResultByActionId(undefined, result);
  }

  public addChat(sender: string, message: string): void {
    this.data.recentChat.push({
      time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      sender: sender || '系统',
      message: message.slice(0, 160),
    });
    if (this.data.recentChat.length > 10) {
      this.data.recentChat = this.data.recentChat.slice(-10);
    }
    this.save();
  }

  public updatePlan(plan: StrategicPlan): void {
    this.data.plan = {
      summary: plan.summary,
      steps: plan.steps.slice(0, 5),
    };
    if (plan.homePos) {
      this.data.homePos = plan.homePos;
    }
    if (plan.memoryNote) {
      this.addNote(plan.memoryNote);
    }
    this.save();
  }

  public markDiarySaved(): void {
    this.data.lastDiaryAt = Date.now();
    this.save();
  }

  /**
   * 2-hour context compression: shrinks active notes/history/chat so prompt tokens stay flat forever.
   */
  public applyCompression(digest: string, coreNotes: string[]): void {
    this.data.compressedDigest = digest.trim().slice(0, 240);
    this.data.notes = coreNotes
      .map((n) => n.trim().slice(0, 80))
      .filter(Boolean)
      .slice(0, 10);
    this.data.recentHistory = this.data.recentHistory.slice(-3);
    this.data.recentChat = this.data.recentChat.slice(-4);
    this.data.lastCompressAt = Date.now();
    this.save();
  }

  public applyGoalUpdate(update: GoalUpdate): string | null {
    const now = Date.now();
    if (update.status === 'done') {
      const doneTitle = this.data.currentGoal?.title ?? update.title ?? '';
      this.data.currentGoal = null;
      this.save();
      return doneTitle ? `已完成目标: ${doneTitle}` : '已清空目标';
    }
    if (update.status === 'expire') {
      const expiredTitle = this.data.currentGoal?.title ?? '';
      if (this.data.currentGoal) {
        this.data.currentGoal.status = 'expired';
        this.data.currentGoal.updatedAt = now;
        this.addNote(`目标超时暂停/未完成: ${expiredTitle} (${this.data.currentGoal.progress})`);
      }
      this.data.currentGoal = null;
      this.save();
      return expiredTitle ? `目标超时过期: ${expiredTitle}` : null;
    }
    if (update.status === 'pause' && this.data.currentGoal) {
      this.data.currentGoal.status = 'paused';
      if (update.progress) {
        this.data.currentGoal.progress = update.progress.trim().slice(0, 80);
      }
      this.data.currentGoal.updatedAt = now;
      this.save();
      return `暂停目标: ${this.data.currentGoal.title} (${this.data.currentGoal.progress})`;
    }
    if (update.status === 'resume' && this.data.currentGoal) {
      this.data.currentGoal.status = 'active';
      this.data.currentGoal.updatedAt = now;
      this.save();
      return `恢复目标: ${this.data.currentGoal.title}`;
    }
    if (update.status === 'set' && update.title && update.title.trim()) {
      this.data.currentGoal = {
        title: update.title.trim().slice(0, 80),
        source: update.source === 'player' ? 'player' : 'self',
        status: 'active',
        progress: (update.progress ?? '刚开始').trim().slice(0, 80),
        targetCount: update.targetCount,
        currentCount: update.currentCount ?? 0,
        createdAt: now,
        updatedAt: now,
      };
      this.save();
      return `设定新目标(${this.data.currentGoal.source}): ${this.data.currentGoal.title}`;
    }
    if (update.status === 'progress' && this.data.currentGoal) {
      this.data.currentGoal.status = 'active';
      if (update.progress) {
        this.data.currentGoal.progress = update.progress.trim().slice(0, 80);
      }
      if (typeof update.currentCount === 'number') {
        this.data.currentGoal.currentCount = update.currentCount;
      }
      this.data.currentGoal.updatedAt = now;
      this.save();
      return `更新目标进度: ${this.data.currentGoal.progress}`;
    }
    return null;
  }
}
