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

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Самостоятельный снимок, не связанный внешним ключом с временной выдачей. */
@Entity
@Table(name = "saved_trips")
public class SavedTrip {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserAccount user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "conversation_id", nullable = false)
    private Conversation conversation;

    @Column(name = "source_search_id", nullable = false)
    private UUID sourceSearchId;

    @Column(name = "source_option_id", nullable = false)
    private UUID sourceOptionId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "criteria_snapshot", nullable = false, columnDefinition = "jsonb")
    private String criteriaSnapshot;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "option_snapshot", nullable = false, columnDefinition = "jsonb")
    private String optionSnapshot;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "walk_snapshot", columnDefinition = "jsonb")
    private String walkSnapshot;

    @Column(name = "outbound_date", nullable = false)
    private LocalDate outboundDate;

    @Column(name = "return_date", nullable = false)
    private LocalDate returnDate;

    @Column(name = "total_amount", precision = 19, scale = 2)
    private BigDecimal totalAmount;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency;

    @Column(name = "checked_at", nullable = false)
    private Instant checkedAt;

    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    protected SavedTrip() {
    }

    public SavedTrip(UserAccount user, Conversation conversation, UUID sourceSearchId, UUID sourceOptionId,
                     String criteriaSnapshot, String optionSnapshot, String walkSnapshot, LocalDate
                     outboundDate, LocalDate returnDate, BigDecimal totalAmount, String currency, Instant
                     checkedAt, Instant savedAt) {
        this.user = user;
        this.conversation = conversation;
        this.sourceSearchId = sourceSearchId;
        this.sourceOptionId = sourceOptionId;
        this.criteriaSnapshot = criteriaSnapshot;
        this.optionSnapshot = optionSnapshot;
        this.walkSnapshot = walkSnapshot;
        this.outboundDate = outboundDate;
        this.returnDate = returnDate;
        this.totalAmount = totalAmount;
        this.currency = currency;
        this.checkedAt = checkedAt;
        this.savedAt = savedAt;
    }

    public UUID getId() {
        return id;
    }

    public UserAccount getUser() {
        return user;
    }

    public Conversation getConversation() {
        return conversation;
    }

    public UUID getSourceSearchId() {
        return sourceSearchId;
    }

    public UUID getSourceOptionId() {
        return sourceOptionId;
    }

    public String getCriteriaSnapshot() {
        return criteriaSnapshot;
    }

    public String getOptionSnapshot() {
        return optionSnapshot;
    }

    public String getWalkSnapshot() {
        return walkSnapshot;
    }

    public LocalDate getOutboundDate() {
        return outboundDate;
    }

    public LocalDate getReturnDate() {
        return returnDate;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCheckedAt() {
        return checkedAt;
    }

    public Instant getSavedAt() {
        return savedAt;
    }
}
