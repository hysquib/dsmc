import fs from 'node:fs';
import path from 'node:path';
import type { AppConfig } from './config.js';
import type { AutonomousAgent, BotControlState } from './agent.js';
import type { DiaryFullEntry } from './diary.js';

interface PersistedControlFile {
  desiredState: BotControlState;
  updatedAt: number;
  note: string;
}

interface HeartbeatResponse {
  ok?: boolean;
  desired_state?: string;
  updated_at?: number;
  note?: string;
}

interface DiaryIdsResponse {
  ok?: boolean;
  ids?: string[];
}

const DIARY_SYNC_BATCH_SIZE = 20;

export class RemoteControlClient {
  private pollTimer: NodeJS.Timeout | null = null;
  private isPolling = false;
  private isSyncingDiaries = false;
  private lastWrittenState: BotControlState | null = null;
  private readonly mcAuthUrl: string;
  private readonly dsmcBotSecret: string;
  private readonly botId: string;
  private readonly pollIntervalMs: number;
  private readonly controlStatePath: string;

  constructor(
    config: AppConfig,
    private readonly agent: AutonomousAgent,
  ) {
    this.mcAuthUrl = (config.mcAuthUrl || '').trim().replace(/\/+$/, '');
    this.dsmcBotSecret = (config.dsmcBotSecret || '').trim();
    this.botId = (config.botId || 'dafeiyu').trim() || 'dafeiyu';
    this.pollIntervalMs = Math.max(5000, config.mcAuthPollIntervalMs ?? 30000);
    this.controlStatePath =
      (config.controlStatePath || '').trim() ||
      path.join(path.dirname(config.memoryPath), 'control_state.json');
  }

  public isEnabled(): boolean {
    return Boolean(this.mcAuthUrl && this.dsmcBotSecret.length >= 32);
  }

  public async start(): Promise<void> {
    const initial = this.readLocalControlState();
    if (initial && initial.desiredState !== this.agent.getAdminMode()) {
      console.log(`[RemoteControl] Restoring persisted control state: ${initial.desiredState}`);
      await this.agent.setAdminMode(initial.desiredState);
    }
    this.writeLocalControlState(this.agent.getAdminMode(), initial?.updatedAt ?? 0, initial?.note ?? '');

    if (!this.isEnabled()) {
      console.log('[RemoteControl] Disabled (MC_AUTH_URL or DSMC_BOT_SECRET not configured).');
      return;
    }

    console.log(
      `[RemoteControl] Enabled -> ${this.mcAuthUrl} (botId=${this.botId}, controlPoll=${this.pollIntervalMs}ms, diarySync=event-driven)`,
    );

    void this.pollOnce();
    void this.syncMissingDiaries();

    this.pollTimer = setInterval(() => {
      void this.pollOnce();
    }, this.pollIntervalMs);
  }

  public stop(): void {
    if (this.pollTimer) {
      clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
  }

  public syncSingleDiary(entry: DiaryFullEntry): void {
    if (!this.isEnabled()) return;
    void this.uploadDiaryBatch([entry]);
  }

  private readLocalControlState(): PersistedControlFile | null {
    try {
      if (!fs.existsSync(this.controlStatePath)) return null;
      const raw = fs.readFileSync(this.controlStatePath, 'utf-8');
      const parsed = JSON.parse(raw) as Partial<PersistedControlFile>;
      if (parsed.desiredState === 'online' || parsed.desiredState === 'rest' || parsed.desiredState === 'offline') {
        return {
          desiredState: parsed.desiredState,
          updatedAt: typeof parsed.updatedAt === 'number' ? parsed.updatedAt : 0,
          note: typeof parsed.note === 'string' ? parsed.note : '',
        };
      }
    } catch (err) {
      console.warn('[RemoteControl] Failed to read local control state:', err);
    }
    return null;
  }

  private writeLocalControlState(desiredState: BotControlState, updatedAt: number, note: string): void {
    try {
      const dir = path.dirname(this.controlStatePath);
      fs.mkdirSync(dir, { recursive: true });
      const payload: PersistedControlFile = { desiredState, updatedAt, note };
      const tmpPath = `${this.controlStatePath}.tmp`;
      fs.writeFileSync(tmpPath, JSON.stringify(payload, null, 2), 'utf-8');
      fs.renameSync(tmpPath, this.controlStatePath);
      this.lastWrittenState = desiredState;
    } catch (err) {
      console.warn('[RemoteControl] Failed to write local control state:', err);
    }
  }

  private authHeaders(): Record<string, string> {
    return {
      authorization: `Bearer ${this.dsmcBotSecret}`,
      'content-type': 'application/json',
    };
  }

  private async pollOnce(): Promise<void> {
    if (this.isPolling || !this.isEnabled()) return;
    this.isPolling = true;
    try {
      const snap = this.agent.getTelemetrySnapshot();
      const res = await fetch(`${this.mcAuthUrl}/api/bot/heartbeat`, {
        method: 'POST',
        headers: this.authHeaders(),
        body: JSON.stringify({
          bot_id: this.botId,
          reported_state: snap.reportedState,
          in_world: snap.inWorld,
          is_sleeping: snap.isSleeping,
          current_goal: snap.currentGoal,
          position_text: snap.positionText,
          health: snap.health,
          food: snap.food,
        }),
        signal: AbortSignal.timeout(10000),
      });

      if (!res.ok) {
        console.warn(`[RemoteControl] Heartbeat HTTP ${res.status}`);
        return;
      }

      const data = (await res.json()) as HeartbeatResponse;
      const desired = data.desired_state;
      if (desired === 'online' || desired === 'rest' || desired === 'offline') {
        const updatedAt = typeof data.updated_at === 'number' ? data.updated_at : 0;
        const note = typeof data.note === 'string' ? data.note : '';
        if (this.lastWrittenState !== desired) {
          this.writeLocalControlState(desired, updatedAt, note);
        }
        if (this.agent.getAdminMode() !== desired) {
          await this.agent.setAdminMode(desired);
        }
      }
    } catch (err) {
      console.warn('[RemoteControl] Heartbeat error:', err instanceof Error ? err.message : err);
    } finally {
      this.isPolling = false;
    }
  }

  public async syncMissingDiaries(): Promise<void> {
    if (this.isSyncingDiaries || !this.isEnabled()) return;
    this.isSyncingDiaries = true;
    try {
      const localEntries = this.agent.diary.listAllEntriesWithContent();
      if (localEntries.length === 0) return;

      const remoteIds = new Set<string>();
      const idsRes = await fetch(
        `${this.mcAuthUrl}/api/bot/diaries/ids?bot_id=${encodeURIComponent(this.botId)}`,
        {
          method: 'GET',
          headers: { authorization: `Bearer ${this.dsmcBotSecret}` },
          signal: AbortSignal.timeout(10000),
        },
      );
      if (idsRes.ok) {
        const idsJson = (await idsRes.json()) as DiaryIdsResponse;
        for (const id of idsJson.ids ?? []) {
          remoteIds.add(String(id).toUpperCase());
        }
      } else {
        console.warn(`[RemoteControl] Fetch diary IDs HTTP ${idsRes.status}`);
        return;
      }

      const missing = localEntries.filter((e) => !remoteIds.has(e.id.toUpperCase()));
      if (missing.length === 0) return;

      console.log(`[RemoteControl] Syncing ${missing.length} historical diary entries to mc-auth...`);
      for (let i = 0; i < missing.length; i += DIARY_SYNC_BATCH_SIZE) {
        const batch = missing.slice(i, i + DIARY_SYNC_BATCH_SIZE);
        const ok = await this.uploadDiaryBatch(batch);
        if (!ok) break;
      }
    } catch (err) {
      console.warn('[RemoteControl] Historical diary sync failed:', err instanceof Error ? err.message : err);
    } finally {
      this.isSyncingDiaries = false;
    }
  }

  private async uploadDiaryBatch(entries: DiaryFullEntry[]): Promise<boolean> {
    if (entries.length === 0) return true;
    try {
      const res = await fetch(`${this.mcAuthUrl}/api/bot/diaries/sync`, {
        method: 'POST',
        headers: this.authHeaders(),
        body: JSON.stringify({
          bot_id: this.botId,
          entries: entries.map((e) => ({
            id: e.id,
            timestamp: e.timestamp,
            title: e.title,
            keywords: e.keywords,
            content: e.content,
            file: e.file,
          })),
        }),
        signal: AbortSignal.timeout(15000),
      });
      if (!res.ok) {
        console.warn(`[RemoteControl] Diary sync HTTP ${res.status}`);
        return false;
      }
      console.log(`[RemoteControl] Synced ${entries.length} diary entry(ies): ${entries.map((e) => e.id).join(', ')}`);
      return true;
    } catch (err) {
      console.warn('[RemoteControl] Diary upload error:', err instanceof Error ? err.message : err);
      return false;
    }
  }
}
