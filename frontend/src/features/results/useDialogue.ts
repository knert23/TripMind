import { useEffect, useState } from 'react';
import { getConversation } from '../profile/api';
import type { Conversation } from '../profile/api';
import type { ConversationMessage } from '../planner/api';

type State = {
  conversationId: string;
  data?: Conversation;
  messages: ConversationMessage[];
  error?: boolean;
};

function merge(before: ConversationMessage[], after: ConversationMessage[]) {
  const entries = new Map(before.map(message => [message.id, message]));
  after.forEach(message => { if (message?.id) entries.set(message.id, message); });
  return [...entries.values()].sort((a, b) => a.sequence - b.sequence);
}

export function useDialogue(conversationId?: string) {
  const [state, setState] = useState<State>();
  const [attempt, setAttempt] = useState(0);
  const current = state?.conversationId === conversationId ? state : undefined;

  useEffect(() => {
    if (!conversationId) return;
    const request = new AbortController();
    void getConversation(conversationId, request.signal).then(
      data => {
        if (!request.signal.aborted && data.summary.id === conversationId) {
          setState(previous => ({
            conversationId, data,
            messages: merge(data.messages, previous?.conversationId === conversationId ? previous.messages : []),
          }));
        }
      },
      () => {
        if (!request.signal.aborted) setState(previous => ({
          conversationId,
          data: previous?.conversationId === conversationId ? previous.data : undefined,
          messages: previous?.conversationId === conversationId ? previous.messages : [],
          error: true,
        }));
      },
    );
    return () => request.abort();
  }, [attempt, conversationId]);

  return {
    data: current?.data,
    history: current?.messages ?? [],
    loading: Boolean(conversationId && !current?.data && !current?.error),
    error: current?.error === true,
    retry: () => {
      setState(prior => prior?.conversationId === conversationId && prior ? { ...prior, error: undefined } : prior);
      setAttempt(value => value + 1);
    },
    append: (...messages: ConversationMessage[]) => {
      if (!conversationId) return;
      setState(previous => ({
        conversationId,
        data: previous?.conversationId === conversationId ? previous.data : undefined,
        messages: merge(previous?.conversationId === conversationId ? previous.messages : [], messages),
        error: previous?.conversationId === conversationId ? previous.error : undefined,
      }));
    },
  };
}

export type Dialogue = ReturnType<typeof useDialogue>;
