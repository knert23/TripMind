package ru.tripmind.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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

/** У диалога один владелец: аккаунт либо маркер активной гостевой сессии. */
@Entity
@Table(name = "conversations")
public class Conversation {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id")
    private UserAccount user;

    @Column(name = "guest_session_id")
    private UUID guestSessionId;

    @Column(name = "title", nullable = false, length = 255)
    private String title;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "criteria_draft", columnDefinition = "jsonb")
    private String criteriaDraft;

    @Column(name = "selected_search_id")
    private UUID selectedSearchId;

    @Column(name = "selected_option_id")
    private UUID selectedOptionId;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "last_message_at")
    private Instant lastMessageAt;

    protected Conversation() {
    }

    private Conversation(UserAccount user, UUID guestSessionId, String title, String criteriaDraft, UUID
                         selectedSearchId, UUID selectedOptionId, Instant createdAt, Instant lastMessageAt) {
        this.user = user;
        this.guestSessionId = guestSessionId;
        this.title = title;
        this.criteriaDraft = criteriaDraft;
        this.selectedSearchId = selectedSearchId;
        this.selectedOptionId = selectedOptionId;
        this.createdAt = createdAt;
        this.lastMessageAt = lastMessageAt;
    }

    public static Conversation forGuest(UUID guestSessionId, String title, Instant createdAt) {
        return new Conversation(null, java.util.Objects.requireNonNull(guestSessionId), title,
                null, null, null, createdAt, null);
    }

    public static Conversation forUser(UserAccount user, String title, Instant createdAt) {
        return new Conversation(java.util.Objects.requireNonNull(user), null, title,
                null, null, null, createdAt, null);
    }

    /** Сервис предварительно проверяет, что маркер гостя относится к исходной сессии. */
    public void transferTo(UserAccount owner) {
        if (guestSessionId == null) {
            throw new IllegalStateException("Only a guest conversation may be transferred");
        }
        user = java.util.Objects.requireNonNull(owner);
        guestSessionId = null;
    }

    public void recordActivity(Instant at) {
        lastMessageAt = java.util.Objects.requireNonNull(at);
    }

    public void updateCriteriaDraft(String criteriaDraft) {
        this.criteriaDraft = criteriaDraft;
    }

    public void selectOption(UUID searchId, UUID optionId) {
        this.selectedSearchId = java.util.Objects.requireNonNull(searchId);
        this.selectedOptionId = java.util.Objects.requireNonNull(optionId);
    }

    public void clearSelection() {
        this.selectedSearchId = null;
        this.selectedOptionId = null;
    }

    public UUID getId() {
        return id;
    }

    public UserAccount getUser() {
        return user;
    }

    public UUID getGuestSessionId() {
        return guestSessionId;
    }

    public String getTitle() {
        return title;
    }

    public String getCriteriaDraft() {
        return criteriaDraft;
    }

    public UUID getSelectedSearchId() {
        return selectedSearchId;
    }

    public UUID getSelectedOptionId() {
        return selectedOptionId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastMessageAt() {
        return lastMessageAt;
    }
}
