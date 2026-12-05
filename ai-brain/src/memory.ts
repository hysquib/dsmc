import fs from 'node:fs';
import path from 'node:path';
import type { StrategicPlan, Vec3 } from './types.js';

export interface HistoryEntry {
  time: string;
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

  public addHistory(thought: string, action: string): HistoryEntry {
    const entry: HistoryEntry = {
      time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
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

  public attachResultToLastHistory(result: string): void {
    const last = this.data.recentHistory[this.data.recentHistory.length - 1];
    if (last) {
      last.result = result.slice(0, 100);
      this.save();
    }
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
}
