package local.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.*;
import org.springframework.web.socket.server.HandshakeInterceptor;
import java.util.*;
import java.util.concurrent.*;
import static local.chat.Store.*;

@Configuration
@EnableWebSocket
public class SocketHub extends TextWebSocketHandler implements WebSocketConfigurer {
    private record Client(String user,HttpSession http,WebSocketSession socket,java.util.concurrent.atomic.AtomicBoolean queued,java.util.concurrent.atomic.AtomicBoolean dirty) {}
    private final Store s;
    private final ObjectMapper json;
    private final Map<String,Client> clients=new ConcurrentHashMap<>();
    private final ThreadPoolExecutor sends=new ThreadPoolExecutor(4,4,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(256),r -> { Thread t=new Thread(r,"chat-push"); t.setDaemon(true); return t; },new ThreadPoolExecutor.AbortPolicy());
    public SocketHub(Store s,ObjectMapper json) { this.s=s; this.json=json; }
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(this,"/ws").addInterceptors(new HandshakeInterceptor() {
            public boolean beforeHandshake(ServerHttpRequest req,ServerHttpResponse res,WebSocketHandler handler,Map<String,Object> attrs) {
                if(req instanceof ServletServerHttpRequest servlet) {
                    HttpSession http=servlet.getServletRequest().getSession(false);
                    if(http!=null && http.getAttribute(Auth.USER)!=null) { attrs.put("http",http); attrs.put("user",http.getAttribute(Auth.USER)); return true; }
                }
                return false;
            }
            public void afterHandshake(ServerHttpRequest a,ServerHttpResponse b,WebSocketHandler c,Exception e) {}
        });
    }
    @Override public void afterConnectionEstablished(WebSocketSession socket) throws Exception {
        String user=socket.getAttributes().get("user").toString();
        // 每个账号最多8个网页连接，适合多终端且避免无限堆积连接。
        if(clients.values().stream().filter(c -> c.user().equals(user)).count()>=8) { socket.close(CloseStatus.POLICY_VIOLATION); return; }
        socket.setTextMessageSizeLimit(1024);
        clients.put(socket.getId(),new Client(user,(HttpSession)socket.getAttributes().get("http"),new ConcurrentWebSocketSessionDecorator(socket,3000,64*1024),new java.util.concurrent.atomic.AtomicBoolean(),new java.util.concurrent.atomic.AtomicBoolean()));
        socket.sendMessage(new TextMessage("{\"type\":\"ready\"}"));
    }
    @Override protected void handleTextMessage(WebSocketSession socket,TextMessage message) throws Exception {
        Client c=clients.get(socket.getId());
        if(c!=null && valid(c)) submit(c,"{\"type\":\"pong\"}"); else socket.close(CloseStatus.POLICY_VIOLATION);
    }
    @Override public void afterConnectionClosed(WebSocketSession socket,CloseStatus status) { clients.remove(socket.getId()); }
    @Override public void handleTransportError(WebSocketSession socket,Throwable e) { close(clients.remove(socket.getId())); }
    private boolean valid(Client c) {
        try {
            var user=s.user(c.user());
            return c.user().equals(c.http().getAttribute(Auth.USER)) && Boolean.TRUE.equals(user.get("ENABLED")) && str(user,"password_hash").equals(c.http().getAttribute("passwordStamp"));
        } catch(Exception e) { return false; }
    }
    private void close(Client c) { if(c!=null) try { c.socket().close(CloseStatus.SESSION_NOT_RELIABLE); } catch(Exception ignored) {} }
    void closeUser(String user) { clients.forEach((id,c) -> { if(c.user().equals(user)) { clients.remove(id); close(c); } }); }
    void closeSession(String session) { clients.forEach((id,c) -> { if(c.http().getId().equals(session)) { clients.remove(id); close(c); } }); }
    private void submit(Client c,String message) {
        // 推送只通知客户端拉取持久化消息；合并短时间内的通知，避免群消息乘以终端数形成无界队列。
        c.dirty().set(true);
        if(!c.queued().compareAndSet(false,true)) return;
        try { sends.execute(() -> {
            try {
                while(c.dirty().getAndSet(false) && c.socket().isOpen()) c.socket().sendMessage(new TextMessage("{\"type\":\"refresh\"}"));
            } catch(Exception e) { clients.remove(c.socket().getId()); close(c); }
            finally { c.queued().set(false); if(c.dirty().get()) submit(c,message); }
        }); }
        catch(RejectedExecutionException e) { clients.remove(c.socket().getId()); close(c); }
    }
    void notifyUsers(Collection<String> users,Map<String,Object> event) {
        try { String body=json.writeValueAsString(event); clients.values().forEach(c -> { if(users.contains(c.user())) submit(c,body); }); }
        catch(Exception e) { throw new IllegalStateException(e); }
    }
    void changed(String... users) { notifyUsers(Set.of(users),Map.of("type","refresh")); }
    void message(History.Message message) {
        var users=new HashSet<String>();
        s.rows("SELECT user_id FROM members WHERE conversation_id=?",message.conversationId()).forEach(r -> users.add(str(r,"user_id")));
        notifyUsers(users,Map.of("type","message","conversationId",message.conversationId(),"seq",message.seq()));
    }
    @Scheduled(fixedDelay=30000) void sweep() { clients.forEach((id,c) -> { if(!valid(c)) { clients.remove(id); close(c); } }); }
    @PreDestroy void stop() { clients.values().forEach(this::close); sends.shutdownNow(); }
}
