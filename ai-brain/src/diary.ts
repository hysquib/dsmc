import fs from 'node:fs';
import path from 'node:path';

export interface DiaryOutline {
  id: string;
  timestamp: string;
  title: string;
  keywords: string[];
  file: string;
}

interface DiaryIndexFile {
  nextSeq: number;
  entries: DiaryOutline[];
}

export class DiaryStore {
  private readonly diaryDir: string;
  private readonly indexPath: string;
  private index: DiaryIndexFile;

  constructor(memoryFilePath: string) {
    this.diaryDir = path.join(path.dirname(memoryFilePath), 'diaries');
    this.indexPath = path.join(this.diaryDir, 'index.json');
    this.index = this.loadIndex();
  }

  private loadIndex(): DiaryIndexFile {
    try {
      if (fs.existsSync(this.indexPath)) {
        const raw = fs.readFileSync(this.indexPath, 'utf-8');
        const parsed = JSON.parse(raw) as Partial<DiaryIndexFile>;
        const entries = Array.isArray(parsed.entries) ? parsed.entries : [];
        const nextSeq = typeof parsed.nextSeq === 'number' ? parsed.nextSeq : entries.length + 1;
        return { nextSeq, entries };
      }
    } catch (err) {
      console.warn('[Diary] Failed to load diary index, starting fresh:', err);
    }
    return { nextSeq: 1, entries: [] };
  }

  private saveIndex(): void {
    fs.mkdirSync(this.diaryDir, { recursive: true });
    fs.writeFileSync(this.indexPath, JSON.stringify(this.index, null, 2), 'utf-8');
  }

  public writeEntry(title: string, keywords: string[], content: string): DiaryOutline {
    fs.mkdirSync(this.diaryDir, { recursive: true });

    const seq = this.index.nextSeq++;
    const id = `D${String(seq).padStart(3, '0')}`;
    const now = new Date();
    const pad = (n: number) => String(n).padStart(2, '0');
    const datePart = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
    const timePart = `${pad(now.getHours())}-${pad(now.getMinutes())}`;
    const timestamp = `${datePart} ${pad(now.getHours())}:${pad(now.getMinutes())}`;
    const file = `${id}_${datePart}_${timePart}.md`;

    const cleanKeywords = keywords
      .map((k) => k.trim())
      .filter(Boolean)
      .slice(0, 6);

    const md = [
      `# ${id} · ${title.trim()}`,
      `- 时间: ${timestamp}`,
      `- 关键词: ${cleanKeywords.join(', ') || '日常生存'}`,
      '',
      content.trim(),
      '',
    ].join('\n');

    fs.writeFileSync(path.join(this.diaryDir, file), md, 'utf-8');

    const outline: DiaryOutline = {
      id,
      timestamp,
      title: title.trim().slice(0, 48),
      keywords: cleanKeywords,
      file,
    };
    this.index.entries.push(outline);
    this.saveIndex();
    return outline;
  }

  public getOutlines(maxCount = 15): DiaryOutline[] {
    return this.index.entries.slice(-maxCount);
  }

  public formatOutlinesForPrompt(maxCount = 15): string {
    const list = this.getOutlines(maxCount);
    if (list.length === 0) return '暂无日记';
    return list
      .map((e) => `[${e.id} ${e.timestamp.slice(5)}] ${e.title} (词:${e.keywords.join('/')})`)
      .join('\n');
  }

  public readEntry(query: string): { outline: DiaryOutline; content: string } | null {
    const q = query.trim();
    if (!q || this.index.entries.length === 0) return null;

    const upper = q.toUpperCase();
    let match = this.index.entries.find((e) => e.id.toUpperCase() === upper);

    if (!match) {
      const lower = q.toLowerCase();
      // Search newest first by keyword or title substring
      for (let i = this.index.entries.length - 1; i >= 0; i--) {
        const e = this.index.entries[i];
        const hit =
          e.title.toLowerCase().includes(lower) ||
          e.keywords.some((k) => k.toLowerCase().includes(lower));
        if (hit) {
          match = e;
          break;
        }
      }
    }

    if (!match) return null;

    try {
      const fullPath = path.join(this.diaryDir, match.file);
      if (!fs.existsSync(fullPath)) return null;
      const content = fs.readFileSync(fullPath, 'utf-8').trim();
      return { outline: match, content: content.slice(0, 1200) };
    } catch (err) {
      console.warn(`[Diary] Failed to read diary ${match.id}:`, err);
      return null;
    }
  }

  public getEntryWithContentById(id: string): DiaryFullEntry | null {
    const upper = id.trim().toUpperCase();
    const match = this.index.entries.find((e) => e.id.toUpperCase() === upper);
    if (!match) return null;
    try {
      const fullPath = path.join(this.diaryDir, match.file);
      if (!fs.existsSync(fullPath)) return null;
      const content = fs.readFileSync(fullPath, 'utf-8').trim();
      return { ...match, content };
    } catch (err) {
      console.warn(`[Diary] Failed to read full diary ${match.id}:`, err);
      return null;
    }
  }

  public listAllEntriesWithContent(): DiaryFullEntry[] {
    const result: DiaryFullEntry[] = [];
    for (const outline of this.index.entries) {
      try {
        const fullPath = path.join(this.diaryDir, outline.file);
        if (!fs.existsSync(fullPath)) continue;
        const content = fs.readFileSync(fullPath, 'utf-8').trim();
        if (!content) continue;
        result.push({ ...outline, content });
      } catch (err) {
        console.warn(`[Diary] Failed to read diary ${outline.id} for sync:`, err);
      }
    }
    return result;
  }
}

export interface DiaryFullEntry extends DiaryOutline {
  content: string;
}
