package org.sqlagent.infrastructure.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class ConversationMemoryService {

    @Value("${app.conversation.max-turns:8}")
    private int maxTurns;

    @Value("${app.conversation.max-sessions:500}")
    private int maxSessions;

    private final Map<String, SessionConversation> sessions = new ConcurrentHashMap<>();
    private final AtomicLong touchSequence = new AtomicLong(0);

    public String normalizeSessionId(String rawSessionId) {
        if (rawSessionId == null || rawSessionId.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return rawSessionId.trim();
    }

    public String buildContext(String database, String sessionId) {
        String key = buildKey(database, sessionId);
        SessionConversation sessionConversation = sessions.get(key);
        if (sessionConversation == null) {
            return "";
        }

        List<ChatMessage> snapshot;
        synchronized (sessionConversation) {
            sessionConversation.lastTouched = touchSequence.incrementAndGet();
            snapshot = new ArrayList<>(sessionConversation.memory.messages());
        }
        if (snapshot.isEmpty()) {
            return "";
        }

        StringBuilder builder = new StringBuilder();
        builder.append("Conversation History:\n");
        int index = 1;
        for (int i = 0; i < snapshot.size(); i++) {
            ChatMessage message = snapshot.get(i);
            if (message instanceof UserMessage userMessage) {
                builder.append(index).append(". User: ").append(normalizeText(userMessage.singleText(), 500)).append('\n');
                String assistantText = findNextAssistant(snapshot, i + 1);
                if (!assistantText.isBlank()) {
                    builder.append("   Assistant: ").append(assistantText).append('\n');
                }
                index++;
            }
        }
        return builder.toString().trim();
    }

    public void appendTurn(
            String database,
            String sessionId,
            String userQuestion,
            String assistantAnswer,
            String generatedSql) {
        if (userQuestion == null || userQuestion.isBlank()) {
            return;
        }
        String key = buildKey(database, sessionId);
        int safeMaxTurns = Math.max(1, maxTurns);
        SessionConversation sessionConversation = sessions.computeIfAbsent(
                key,
                k -> new SessionConversation(MessageWindowChatMemory.withMaxMessages(safeMaxTurns * 2))
        );
        synchronized (sessionConversation) {
            String normalizedQuestion = normalizeText(userQuestion, 500);
            String normalizedAnswer = normalizeText(assistantAnswer, 1000);
            String normalizedSql = normalizeText(generatedSql, 1500);
            sessionConversation.memory.add(UserMessage.from(normalizedQuestion));
            sessionConversation.memory.add(AiMessage.from(buildAssistantPayload(normalizedAnswer, normalizedSql)));
            sessionConversation.lastTouched = touchSequence.incrementAndGet();
        }
        evictIfNeeded();
    }

    private void evictIfNeeded() {
        int safeMaxSessions = Math.max(50, maxSessions);
        if (sessions.size() <= safeMaxSessions) {
            return;
        }
        String oldestKey = null;
        long oldestTouch = Long.MAX_VALUE;
        for (Map.Entry<String, SessionConversation> entry : sessions.entrySet()) {
            long touched = entry.getValue().lastTouched;
            if (touched < oldestTouch) {
                oldestTouch = touched;
                oldestKey = entry.getKey();
            }
        }
        if (oldestKey != null) {
            sessions.remove(oldestKey);
        }
    }

    private String buildKey(String database, String sessionId) {
        String db = (database == null || database.isBlank()) ? "default" : database.trim().toLowerCase();
        String sid = (sessionId == null || sessionId.isBlank()) ? "anonymous" : sessionId.trim();
        return db + "::" + sid;
    }

    private String normalizeText(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...(truncated)";
    }

    private String buildAssistantPayload(String answer, String sql) {
        if (sql == null || sql.isBlank()) {
            return answer;
        }
        if (answer == null || answer.isBlank()) {
            return "SQL: " + sql;
        }
        return answer + " SQL: " + sql;
    }

    private String findNextAssistant(List<ChatMessage> messages, int startIndex) {
        for (int i = startIndex; i < messages.size(); i++) {
            ChatMessage message = messages.get(i);
            if (message instanceof AiMessage aiMessage) {
                return normalizeText(aiMessage.text(), 1500);
            }
            if (message instanceof UserMessage) {
                break;
            }
        }
        return "";
    }

    private static class SessionConversation {
        private final ChatMemory memory;
        private long lastTouched;

        private SessionConversation(ChatMemory memory) {
            this.memory = memory;
        }
    }
}
