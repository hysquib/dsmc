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
  notes: string[];
  recentHistory: HistoryEntry[];
  recentChat: ChatRecord[];
  deathCount: number;
}

export class MemoryStore {
  private readonly filePath: string;
  public data: PersistedMemory;

  constructor(filePath: string) {
    this.filePath = filePath;
    this.data = this.load();
  }

  private load(): PersistedMemory {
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
          notes: Array.isArray(parsed.notes) ? parsed.notes.slice(-30) : [],
          recentHistory: Array.isArray(parsed.recentHistory) ? parsed.recentHistory.slice(-15) : [],
          recentChat: Array.isArray(parsed.recentChat) ? parsed.recentChat.slice(-12) : [],
          deathCount: typeof parsed.deathCount === 'number' ? parsed.deathCount : 0,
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
      notes: [],
      recentHistory: [],
      recentChat: [],
      deathCount: 0,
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
    const clean = note.trim();
    if (!clean) return;
    if (this.data.notes[this.data.notes.length - 1] === clean) return;
    this.data.notes.push(clean);
    if (this.data.notes.length > 30) {
      this.data.notes = this.data.notes.slice(-30);
    }
    this.save();
  }

  public addHistory(thought: string, action: string): HistoryEntry {
    const entry: HistoryEntry = {
      time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      thought: thought.slice(0, 120),
      action,
    };
    this.data.recentHistory.push(entry);
    if (this.data.recentHistory.length > 15) {
      this.data.recentHistory = this.data.recentHistory.slice(-15);
    }
    this.save();
    return entry;
  }

  public attachResultToLastHistory(result: string): void {
    const last = this.data.recentHistory[this.data.recentHistory.length - 1];
    if (last) {
      last.result = result.slice(0, 140);
      this.save();
    }
  }

  public addChat(sender: string, message: string): void {
    this.data.recentChat.push({
      time: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
      sender: sender || '系统',
      message: message.slice(0, 200),
    });
    if (this.data.recentChat.length > 12) {
      this.data.recentChat = this.data.recentChat.slice(-12);
    }
    this.save();
  }

  public updatePlan(plan: StrategicPlan): void {
    this.data.plan = {
      summary: plan.summary,
      steps: plan.steps.slice(0, 6),
    };
    if (plan.homePos) {
      this.data.homePos = plan.homePos;
    }
    if (plan.memoryNote) {
      this.addNote(plan.memoryNote);
    }
    this.save();
  }
}
