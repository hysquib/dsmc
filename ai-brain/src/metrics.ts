import fs from 'node:fs';
import path from 'node:path';

export interface BucketStats {
  requests: number;
  cacheHitTokens: number;
  cacheMissTokens: number;
  outputTokens: number;
}

export interface HourlyReport {
  hour: string;
  byTask: Record<string, BucketStats>;
  byTrigger: Record<string, BucketStats>;
  playerReplyCount: number;
  avgPlayerReplyMs: number;
  maxPlayerReplyMs: number;
}

export class MetricsTracker {
  private readonly filePath: string;
  private currentHour = '';
  private byTask: Record<string, BucketStats> = {};
  private byTrigger: Record<string, BucketStats> = {};
  private replyLatenciesMs: number[] = [];

  constructor(memoryFilePath: string) {
    this.filePath = path.join(path.dirname(memoryFilePath), 'metrics.json');
    this.currentHour = this.getHourKey();
  }

  private getHourKey(): string {
    const d = new Date();
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:00`;
  }

  private maybeRollHour(): void {
    const nowHour = this.getHourKey();
    if (nowHour !== this.currentHour) {
      this.flushHourlySummary();
      this.currentHour = nowHour;
      this.byTask = {};
      this.byTrigger = {};
      this.replyLatenciesMs = [];
    }
  }

  public recordLlmCall(
    task: string,
    trigger: string,
    cacheHit: number,
    cacheMiss: number,
    output: number,
  ): void {
    this.maybeRollHour();
    this.addBucket(this.byTask, task, cacheHit, cacheMiss, output);
    this.addBucket(this.byTrigger, trigger, cacheHit, cacheMiss, output);
  }

  public recordPlayerReplyLatency(ms: number): void {
    this.maybeRollHour();
    if (ms >= 0 && ms < 120000) {
      this.replyLatenciesMs.push(Math.round(ms));
    }
  }

  private addBucket(
    map: Record<string, BucketStats>,
    key: string,
    hit: number,
    miss: number,
    out: number,
  ): void {
    const b = map[key] ?? { requests: 0, cacheHitTokens: 0, cacheMissTokens: 0, outputTokens: 0 };
    b.requests += 1;
    b.cacheHitTokens += hit;
    b.cacheMissTokens += miss;
    b.outputTokens += out;
    map[key] = b;
  }

  public buildReport(): HourlyReport {
    const count = this.replyLatenciesMs.length;
    const sum = this.replyLatenciesMs.reduce((a, b) => a + b, 0);
    const max = count > 0 ? Math.max(...this.replyLatenciesMs) : 0;
    return {
      hour: this.currentHour,
      byTask: this.byTask,
      byTrigger: this.byTrigger,
      playerReplyCount: count,
      avgPlayerReplyMs: count > 0 ? Math.round(sum / count) : 0,
      maxPlayerReplyMs: max,
    };
  }

  public flushHourlySummary(): void {
    const report = this.buildReport();
    const totalReqs = Object.values(report.byTask).reduce((s, b) => s + b.requests, 0);
    if (totalReqs === 0) return;

    const totalHit = Object.values(report.byTask).reduce((s, b) => s + b.cacheHitTokens, 0);
    const totalMiss = Object.values(report.byTask).reduce((s, b) => s + b.cacheMissTokens, 0);
    const totalOut = Object.values(report.byTask).reduce((s, b) => s + b.outputTokens, 0);
    const pct = totalHit + totalMiss > 0 ? Math.round((totalHit / (totalHit + totalMiss)) * 100) : 0;

    console.log(
      `[Metrics ${report.hour}] reqs=${totalReqs} cacheHit=${totalHit}/${totalHit + totalMiss} (${pct}%) ` +
      `out=${totalOut} replyAvg=${report.avgPlayerReplyMs}ms (n=${report.playerReplyCount}) ` +
      `tasks=${JSON.stringify(report.byTask)} triggers=${JSON.stringify(report.byTrigger)}`,
    );

    try {
      let history: HourlyReport[] = [];
      if (fs.existsSync(this.filePath)) {
        const parsed = JSON.parse(fs.readFileSync(this.filePath, 'utf-8'));
        if (Array.isArray(parsed)) history = parsed;
      }
      history.push(report);
      if (history.length > 72) history = history.slice(-72);
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      fs.writeFileSync(this.filePath, JSON.stringify(history, null, 2), 'utf-8');
    } catch (err) {
      console.warn('[Metrics] Failed to persist metrics:', err);
    }
  }
}
