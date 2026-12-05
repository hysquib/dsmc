import type { AppConfig } from './config.js';

export interface ChatMessage {
  role: 'system' | 'user' | 'assistant';
  content: string;
}

interface DeepSeekUsage {
  prompt_tokens?: number;
  completion_tokens?: number;
  prompt_cache_hit_tokens?: number;
  prompt_cache_miss_tokens?: number;
}

interface DeepSeekApiResponse {
  choices?: Array<{
    message?: {
      content?: string;
      reasoning_content?: string;
    };
  }>;
  usage?: DeepSeekUsage;
  error?: {
    message?: string;
  };
}

export interface TokenUsageCounts {
  cacheHit: number;
  cacheMiss: number;
  output: number;
}

export interface CompletionWithRaw<T> {
  parsed: T;
  rawContent: string;
  usage: TokenUsageCounts;
}

export class DeepSeekClient {
  constructor(private readonly config: AppConfig) {}

  public async completeJson<T>(
    model: string,
    messages: ChatMessage[],
    options: { maxTokens?: number; temperature?: number; useJsonFormat?: boolean } = {},
  ): Promise<T | null> {
    const res = await this.completeJsonWithRaw<T>(model, messages, options);
    return res ? res.parsed : null;
  }

  public async completeJsonWithRaw<T>(
    model: string,
    messages: ChatMessage[],
    options: { maxTokens?: number; temperature?: number; useJsonFormat?: boolean } = {},
  ): Promise<CompletionWithRaw<T> | null> {
    if (!this.config.deepseekApiKey) {
      return null;
    }

    const isReasoner = model.includes('reasoner');
    const body: Record<string, unknown> = {
      model,
      messages,
      max_tokens: options.maxTokens ?? (isReasoner ? 1600 : 420),
    };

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

      const hit = data.usage?.prompt_cache_hit_tokens ?? 0;
      const miss = data.usage?.prompt_cache_miss_tokens ?? (data.usage?.prompt_tokens ?? 0);
      const out = data.usage?.completion_tokens ?? 0;
      if (data.usage) {
        const totalIn = hit + miss;
        const pct = totalIn > 0 ? Math.round((hit / totalIn) * 100) : 0;
        console.log(
          `[TokenUsage] model=${model} cacheHit=${hit}/${totalIn} (${pct}%) out=${out}`,
        );
      }

      const content = data.choices?.[0]?.message?.content?.trim();
      if (!content) {
        console.warn('[DeepSeek] Empty response content');
        return null;
      }

      const parsed = parseLooseJson<T>(content);
      if (!parsed) return null;
      return { parsed, rawContent: content, usage: { cacheHit: hit, cacheMiss: miss, output: out } };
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
