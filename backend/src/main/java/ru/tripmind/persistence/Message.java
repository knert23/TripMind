package ru.tripmind.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/** История и контекст не требуют существования временной выдачи. */
@Entity
@Table(name = "messages")
public class Message {
    public enum Role { USER, ASSISTANT }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    private Conversation conversation;

    @Column(name = "sequence", nullable = false)
    private int sequence;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", nullable = false, length = 16)
    private Role role;

    @Column(name = "text", nullable = false, columnDefinition = "text")
    private String text;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "context_snapshot", columnDefinition = "jsonb")
    private String contextSnapshot;

    @Column(name = "search_id")
    private UUID searchId;

    @Column(name = "selected_option_id")
    private UUID selectedOptionId;

    @Column(name = "request_owner_kind", length = 7)
    private String requestOwnerKind;

    @Column(name = "request_owner_id")
    private UUID requestOwnerId;

    @Column(name = "request_key")
    private UUID requestKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "request_body", columnDefinition = "jsonb")
    private String requestBody;

    protected Message() {
    }

    public Message(Conversation conversation, int sequence, Role role, String text, Instant createdAt, String
                   contextSnapshot, UUID searchId, UUID selectedOptionId) {
        this.conversation = conversation;
        this.sequence = sequence;
        this.role = role;
        this.text = text;
        this.createdAt = createdAt;
        this.contextSnapshot = contextSnapshot;
        this.searchId = searchId;
        this.selectedOptionId = selectedOptionId;
    }

    /** Сохранённый ответ команды для безопасного повтора после перезапуска. */
    public void rememberRequest(String ownerKind, UUID ownerId, UUID key, String body, String context) {
        if (role != Role.ASSISTANT || requestKey != null) {
            throw new IllegalStateException("Only a new assistant reply may record a request");
        }
        requestOwnerKind = java.util.Objects.requireNonNull(ownerKind);
        requestOwnerId = java.util.Objects.requireNonNull(ownerId);
        requestKey = java.util.Objects.requireNonNull(key);
        requestBody = java.util.Objects.requireNonNull(body);
        contextSnapshot = java.util.Objects.requireNonNull(context);
    }

    public String getRequestBody() {
        return requestBody;
    }

    public UUID getId() {
        return id;
    }

    public Conversation getConversation() {
        return conversation;
    }

    public int getSequence() {
        return sequence;
    }

    public Role getRole() {
        return role;
    }

    public String getText() {
        return text;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getContextSnapshot() {
        return contextSnapshot;
    }

    public UUID getSearchId() {
        return searchId;
    }

    public UUID getSelectedOptionId() {
        return selectedOptionId;
    }
}
