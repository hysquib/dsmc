import WebSocket from 'ws';
import type { BridgeMessage } from './types.js';

export class BridgeClient {
  private ws: WebSocket | null = null;
  private reconnectTimer: NodeJS.Timeout | null = null;
  private closedByUser = false;
  private actionSeq = 0;

  constructor(
    private readonly wsUrl: string,
    private readonly onMessage: (msg: BridgeMessage) => void,
    private readonly onConnected?: () => void,
  ) {}

  public connect(): void {
    this.closedByUser = false;
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.openSocket();
  }

  private openSocket(): void {
    if (this.closedByUser) return;
    console.log(`[Bridge] Connecting to ${this.wsUrl} ...`);
    const ws = new WebSocket(this.wsUrl);
    this.ws = ws;

    ws.on('open', () => {
      console.log('[Bridge] Connected to mc-client bridge!');
      this.requestState();
      this.onConnected?.();
    });

    ws.on('message', (raw) => {
      try {
        const parsed = JSON.parse(raw.toString('utf-8')) as BridgeMessage;
        this.onMessage(parsed);
      } catch (err) {
        console.warn('[Bridge] Failed to parse message:', err);
      }
    });

    ws.on('close', () => {
      this.ws = null;
      if (this.closedByUser) return;
      console.warn('[Bridge] Connection closed, retrying in 4s...');
      this.scheduleReconnect();
    });

    ws.on('error', (err) => {
      if (!this.closedByUser) {
        console.warn('[Bridge] WebSocket error:', err.message);
      }
    });
  }

  private scheduleReconnect(): void {
    if (this.closedByUser || this.reconnectTimer) return;
    this.reconnectTimer = setTimeout(() => {
      this.reconnectTimer = null;
      this.openSocket();
    }, 4000);
  }

  public isConnected(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }

  public requestState(): void {
    this.send({ type: 'get_state' });
  }

  public sendAction(action: string, params: Record<string, unknown> = {}): string {
    const actionId = `act-${Date.now()}-${++this.actionSeq}`;
    this.send({
      type: 'action',
      actionId,
      action,
      params,
    });
    return actionId;
  }

  public sendChat(message: string): void {
    const clean = message.trim().replace(/[\r\n]+/g, ' ');
    if (!clean || clean.startsWith('/')) return;
    this.sendAction('chat', { message: clean.slice(0, 200) });
  }

  private send(payload: Record<string, unknown>): void {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(payload));
    }
  }

  public close(): void {
    this.closedByUser = true;
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
  }
}
