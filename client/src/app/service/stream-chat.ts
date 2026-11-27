import { ChatMessage, getApiBaseUrl, ApiError } from '../api';

export type StreamChatHandlers = {
  onUserMessage?: (message: ChatMessage) => void;
  onToken?: (token: string) => void;
  onAssistantMessage?: (message: ChatMessage) => void;
  onDone?: () => void;
  onError?: (error: Error) => void;
  signal?: AbortSignal;
};

/**
 * Framework-agnostic SSE-over-fetch client.
 * Identical to the React version apart from the import path.
 *
 * Note: this uses fetch directly, so Angular HttpClient interceptors
 * (auth headers, error handling) do NOT apply here. Cookies still work
 * because of `credentials: 'include'`.
 */
export async function streamChatMessage(
  sessionId: string,
  content: string,
  handlers: StreamChatHandlers = {},
): Promise<void> {
  const res = await fetch(`${getApiBaseUrl()}/api/chat/sessions/${sessionId}/messages`, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ content }),
    signal: handlers.signal,
  });

  if (!res.ok) {
    let message = res.statusText;
    try {
      const data = await res.json();
      message = data.message ?? data.error ?? message;
    } catch {
      // ignore
    }
    throw new ApiError(res.status, message);
  }

  if (!res.body) {
    throw new Error('No response body for SSE stream');
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';

  const processBlock = (block: string): void => {
    if (!block.trim()) return;

    const lines = block.split(/\r?\n/);
    let event = 'message';
    const dataLines: string[] = [];

    for (const line of lines) {
      if (line.startsWith('event:')) {
        event = line.slice(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart());
      }
    }

    const data = dataLines.join('\n');
    if (!data) return;

    try {
      if (event === 'token') {
        handlers.onToken?.(JSON.parse(data) as string);
      } else if (event === 'user_message') {
        handlers.onUserMessage?.(JSON.parse(data) as ChatMessage);
      } else if (event === 'assistant_message') {
        handlers.onAssistantMessage?.(JSON.parse(data) as ChatMessage);
      } else if (event === 'done') {
        handlers.onDone?.();
      }
    } catch (err) {
      handlers.onError?.(err instanceof Error ? err : new Error('Failed to parse SSE event'));
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      buffer += decoder.decode();
      break;
    }

    buffer += decoder.decode(value, { stream: true });
    const separator = /\r?\n\r?\n/;
    let match = separator.exec(buffer);
    while (match) {
      processBlock(buffer.slice(0, match.index));
      buffer = buffer.slice(match.index + match[0].length);
      match = separator.exec(buffer);
    }
  }

  if (buffer.trim()) processBlock(buffer);
  handlers.onDone?.();
}
