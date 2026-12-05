import type { AppConfig } from './config.js';

export interface ChatMessage {
  role: 'system' | 'user' | 'assistant';
  content: string;
}

interface DeepSeekApiResponse {
  choices?: Array<{
    message?: {
      content?: string;
      reasoning_content?: string;
    };
  }>;
  error?: {
    message?: string;
  };
}

export class DeepSeekClient {
  constructor(private readonly config: AppConfig) {}

  public async completeJson<T>(
    model: string,
    messages: ChatMessage[],
    options: { maxTokens?: number; temperature?: number; useJsonFormat?: boolean } = {},
  ): Promise<T | null> {
    if (!this.config.deepseekApiKey) {
      return null;
    }

    const isReasoner = model.includes('reasoner');
    const body: Record<string, unknown> = {
      model,
      messages,
      max_tokens: options.maxTokens ?? (isReasoner ? 1600 : 500),
    };

    // deepseek-reasoner ignores/rejects temperature & response_format on some endpoints; keep it clean
    if (!isReasoner) {
      body.temperature = options.temperature ?? 0.7;
      if (options.useJsonFormat !== false) {
        body.response_format = { type: 'json_object' };
      }
    }

    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), isReasoner ? 90000 : 30000);

    try {
      const resp = await fetch(`${this.config.deepseekBaseUrl}/v1/chat/completions`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${this.config.deepseekApiKey}`,
        },
        body: JSON.stringify(body),
        signal: controller.signal,
      });

      const data = (await resp.json()) as DeepSeekApiResponse;
      if (!resp.ok) {
        console.error(`[DeepSeek] HTTP ${resp.status}:`, data.error?.message || JSON.stringify(data));
        return null;
      }

      const content = data.choices?.[0]?.message?.content?.trim();
      if (!content) {
        console.warn('[DeepSeek] Empty response content');
        return null;
      }

      return parseLooseJson<T>(content);
    } catch (err) {
      console.error(`[DeepSeek] Request failed (${model}):`, err instanceof Error ? err.message : err);
      return null;
    } finally {
      clearTimeout(timeout);
    }
  }
}

function parseLooseJson<T>(text: string): T | null {
  try {
    return JSON.parse(text) as T;
  } catch {
    // Extract first {...} JSON object block if wrapped in markdown fences
    const match = text.match(/\{[\s\S]*\}/);
    if (!match) {
      console.warn('[DeepSeek] Could not extract JSON from:', text.slice(0, 200));
      return null;
    }
    try {
      return JSON.parse(match[0]) as T;
    } catch (err) {
      console.warn('[DeepSeek] Failed to parse extracted JSON:', err);
      return null;
    }
  }
}
