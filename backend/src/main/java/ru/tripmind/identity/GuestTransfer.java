package ru.tripmind.identity;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import ru.tripmind.persistence.Conversation;
import ru.tripmind.persistence.ConversationRepository;
import ru.tripmind.persistence.MessageRepository;
import ru.tripmind.persistence.SearchJobRepository;
import ru.tripmind.persistence.UserAccount;
import ru.tripmind.web.ApiProblemException;

import java.util.UUID;

/** Вызывается только внутри транзакции AuthService, до ротации HTTP-сессии. */
@Component
@Profile({"dev", "test"})
class GuestTransfer {
    private final ConversationRepository conversations;
    private final MessageRepository messages;
    private final SearchJobRepository searches;

    GuestTransfer(ConversationRepository conversations, MessageRepository messages, SearchJobRepository searches) {
        this.conversations = conversations;
        this.messages = messages;
        this.searches = searches;
    }

    Conversation lockRequested(UUID conversationId, UUID originalGuestBinding) {
        if (conversationId == null) {
            return null;
        }
        if (originalGuestBinding == null) {
            throw ApiProblemException.notFound();
        }
        return conversations.lockForGuest(conversationId, originalGuestBinding)
                .orElseThrow(ApiProblemException::notFound);
    }

    UUID adopt(Conversation locked, UserAccount account) {
        if (locked == null) {
            return null;
        }
        UUID conversationId = locked.getId();
        UUID originalGuestBinding = locked.getGuestSessionId();
        // Переезжает область повторов, а не сами реплики или поиски.
        messages.transferRequestOwner(conversationId, originalGuestBinding, account.getId());
        searches.transferRequestOwner(conversationId, originalGuestBinding, account.getId());
        locked.transferTo(account);
        return conversationId;
    }
}
