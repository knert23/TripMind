package ru.tripmind.conversations;

import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import ru.tripmind.agent.*;
import ru.tripmind.agent.tools.AgentOrchestrator;
import ru.tripmind.identity.ActorResolver;
import ru.tripmind.web.ApiProblemException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;


@RestController
@Profile({"dev","test"})
@RequestMapping("/api/v1/conversations/{chat}/tools/{id}")
class AgentStreamController {
    private final ActorResolver actors;
    private final ConversationService conversations;
    private final AgentOrchestrator agent;
    private final ObjectProvider<GigaChatAiClient> models;
    private final JdbcTemplate db;
    private final JsonMapper mapper;
    private final Map<UUID,Thread> active=new ConcurrentHashMap<>();

    AgentStreamController(ActorResolver actors,ConversationService conversations,AgentOrchestrator agent,
                          ObjectProvider<GigaChatAiClient> models,JdbcTemplate db,JsonMapper mapper) {
        this.actors=actors;
        this.conversations=conversations;
        this.agent=agent;
        this.models=models;
        this.db=db;
        this.mapper=mapper;
    }

    @DeleteMapping
    void cancel(@PathVariable UUID chat,@PathVariable UUID id,HttpServletRequest request,HttpServletResponse response) {
        var detail=conversations.get(actors.requireActor(request),chat);
        if(detail.messages().stream().noneMatch(m->m.id().equals(id))) throw ApiProblemException.notFound();
        active.computeIfPresent(id,(key,thread)->{ thread.interrupt(); return thread; });
        response.setStatus(204);
    }

    @PostMapping(produces="text/event-stream")
    void run(@PathVariable UUID chat,@PathVariable UUID id,HttpServletRequest request,HttpServletResponse response) {
        var actor=actors.requireActor(request);
        var detail=conversations.get(actor,chat);
        var entries=detail.messages();
        if(entries.size()<2 || !entries.getLast().id().equals(id)) throw ApiProblemException.notFound();
        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/event-stream");
        response.setHeader("Cache-Control","no-store");
        response.setHeader("X-Accel-Buffering","no");
        if(active.putIfAbsent(id,Thread.currentThread())!=null) {
            response.setStatus(409);
            return;
        }
        try {
            var snapshot=mapper.readTree(db.queryForObject(
                    "select context_snapshot::text from messages where conversation_id=? and id=? and role='ASSISTANT'",
                    String.class,chat,id));
            if(snapshot.has("tools")) {
                emit(response,"result",snapshot.get("tools"));
                return;
            }
            var reply=snapshot.path("reply");
            var draft=reply.path("criteriaDraft");
            var user=entries.get(entries.size()-2);
            var screen=new TravelScope().screen(user.text(),false,entries.size()>2);
            var client=models.getIfAvailable();
            var output=mapper.createObjectNode();
            if(client!=null && draft.has("destinationCityId") && !reply.has("conflictingFields")
                    && !reply.has("cityChoices")
                    && !reply.path("proposal").has("replan")
                    && !"REFUSE".equals(reply.path("action").asString(""))
                    && !"MANUAL_MODE".equals(reply.path("action").asString(""))
                    && screen.intent()!=TravelScope.Intent.REFUSE && ConversationAgentPreflight.safeText(user.text())) {
                var memory=mapper.createArrayNode();
                var history=mapper.createArrayNode();
                // Только проверенные реплики владельца. Не передаём ключи, сырой JSON поставщиков и геометрию.
                for(var message:entries) {
                    if(message.tools()!=null && !message.tools().isEmpty()) {
                        var previous=message.tools().deepCopy().asObject();
                        previous.remove("get_trip_options");
                        previous.remove("summary");
                        previous.remove("notice");
                        previous.values().forEach(v->{if(v.isObject()) v.asObject().remove("geometry");});
                        if(!previous.isEmpty()) memory.add(previous);
                        if(memory.size()>4) memory.remove(1);
                    }
                }
                for(int i=Math.max(0,entries.size()-14);i<entries.size()-2;i+=2) {
                    var u=entries.get(i);
                    var a=entries.get(i+1);
                    var scoped=new TravelScope().screen(u.text(),false,true);
                    if(scoped.intent()!=TravelScope.Intent.FORWARD || !ConversationAgentPreflight.safeText(u.text())
                            || !ConversationAgentPreflight.safeText(a.text())) continue;
                    history.addObject().put("role","user").put("content",scoped.travelText());
                    history.addObject().put("role","assistant").put("content",a.text());
                }
                var safeDraft=mapper.createObjectNode();
                for(String key:List.of("originCityId","destinationCityId","outboundDate","returnDate","adults",
                        "budget","durationNights","interests","stayTypes","pendingRecommendation","unresolvedFields"))
                    if(draft.has(key)) safeDraft.set(key,draft.get(key));
                String text=screen.intent()==TravelScope.Intent.FORWARD ? screen.travelText() : user.text();
                output=agent.run(chat,safeDraft,text,memory,history,client::toolTurn,
                        status->emit(response,"progress",mapper.valueToTree(status)));
            }
            if(Thread.currentThread().isInterrupted()) return;
            db.update("update messages set context_snapshot=jsonb_set(context_snapshot,'{tools}',cast(? as jsonb)) "+
                    "where id=? and conversation_id=? and not jsonb_exists(context_snapshot,'tools')",output.toString(),id,chat);
            emit(response,"result",output);
        } catch(CancellationException stopped) {
            // Клиент закрыл поток или остановил задачу.
        } finally {
            active.remove(id);
            Thread.interrupted();
        }
    }

    private void emit(HttpServletResponse response,String type,JsonNode data) {
        if(Thread.currentThread().isInterrupted()) throw new CancellationException();
        try {
            var writer=response.getWriter();
            writer.write("event: "+type+"\ndata: "+data+"\n\n");
            writer.flush();
            if(writer.checkError()) throw new CancellationException();
        } catch(IOException closed) { throw new CancellationException(); }
    }
}
