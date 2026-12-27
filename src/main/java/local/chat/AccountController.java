package local.chat;

import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.dao.DuplicateKeyException;
import java.util.*;
import java.util.concurrent.*;
import static local.chat.Store.*;

@RestController
@RequestMapping("/api")
public class AccountController {
    private final Store s;
    private final SocketHub hub;
    private final Semaphore logins=new Semaphore(4);
    private final Map<String,long[]> attempts=new LinkedHashMap<>();
    public AccountController(Store s,SocketHub hub) { this.s=s; this.hub=hub; }
    public record Credentials(String username,String password) {}
    public record UserChange(String password,Boolean enabled) {}
    @PostMapping("/login") Object login(@RequestBody Credentials body,HttpServletRequest req) {
        if(body.username()==null || body.username().length()>32 || body.password()==null || body.password().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72) throw ApiError.bad("用户名或密码格式不正确");
        synchronized(attempts) {
            long time=now(); attempts.entrySet().removeIf(e -> time-e.getValue()[0]>60000);
            if(attempts.size()>10000) attempts.clear();
            long[] entry=attempts.computeIfAbsent(req.getRemoteAddr()+":"+body.username(),k -> new long[]{time,0});
            if(++entry[1]>15) throw new ApiError(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,"登录过于频繁，请一分钟后重试");
        }
        if(!logins.tryAcquire()) throw new ApiError(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,"登录繁忙，请稍后重试");
        try {
            var users=s.rows("SELECT * FROM users WHERE username=?",body.username());
            if(users.isEmpty() || !s.passwords.matches(body.password(),str(users.getFirst(),"password_hash")) || !Boolean.TRUE.equals(users.getFirst().get("ENABLED")))
                throw new ApiError(org.springframework.http.HttpStatus.UNAUTHORIZED,"用户名或密码错误，或账号已禁用");
            HttpSession old=req.getSession(false); if(old!=null) { hub.closeSession(old.getId()); old.invalidate(); }
            HttpSession session=req.getSession(true); session.setAttribute(Auth.USER,str(users.getFirst(),"id"));
            session.setAttribute("passwordStamp",str(users.getFirst(),"password_hash"));
            return publicUser(users.getFirst());
        } finally { logins.release(); }
    }
    @PostMapping("/logout") void logout(HttpServletRequest req) {
        var session=req.getSession(false); if(session!=null) { hub.closeSession(session.getId()); session.invalidate(); }
    }
    @GetMapping("/me") Object me(HttpServletRequest req) {
        return Map.of("user",publicUser(s.user(Auth.user(req))),"maxFileSize",s.config.maxUploadBytes(),"maxGroupMembers",s.config.maxGroupMembers());
    }
    @GetMapping("/users") Object search(@RequestParam(defaultValue="") String q,HttpServletRequest req) {
        String user=Auth.user(req);
        if(q.isBlank() || q.length()>32) return List.of();
        String escaped=q.replace("!","!!").replace("%","!%").replace("_","!_");
        return s.rows("SELECT id,username,admin,enabled FROM users WHERE enabled=TRUE AND id<>? AND LOWER(username) LIKE LOWER(?) ESCAPE '!' ORDER BY username LIMIT 30",user,"%"+escaped+"%").stream().map(Store::publicUser).toList();
    }
    @GetMapping("/admin/users") Object users(@RequestParam(defaultValue="") String q,@RequestParam(defaultValue="0") int page,HttpServletRequest req) {
        s.admin(Auth.user(req));
        String term=q.length()>32?q.substring(0,32):q;
        String escaped=term.replace("!","!!").replace("%","!%").replace("_","!_");
        return s.rows("SELECT id,username,admin,enabled FROM users WHERE LOWER(username) LIKE LOWER(?) ESCAPE '!' ORDER BY admin DESC,username LIMIT 100 OFFSET ?","%"+escaped+"%",Math.max(0,Math.min(page,10000))*100).stream().map(Store::publicUser).toList();
    }
    @PostMapping("/admin/users") Object create(@RequestBody Credentials body,HttpServletRequest req) {
        s.admin(Auth.user(req)); String username=username(body.username()); String hash=s.passwords.encode(password(body.password())); String id=id();
        try { s.db.update("INSERT INTO users VALUES(?,?,?,?,?)",id,username,hash,true,false); }
        catch(DuplicateKeyException e) { throw ApiError.bad("用户名已存在"); }
        return publicUser(s.user(id));
    }
    @PatchMapping("/admin/users/{id}") void update(@PathVariable String id,@RequestBody UserChange body,HttpServletRequest req) {
        s.admin(Auth.user(req)); var user=s.user(id);
        if(Boolean.TRUE.equals(user.get("ADMIN"))) throw ApiError.bad("管理员账号请通过外置配置修改并重启服务");
        if(body.password()!=null) s.db.update("UPDATE users SET password_hash=? WHERE id=?",s.passwords.encode(password(body.password())),id);
        if(body.enabled()!=null) s.db.update("UPDATE users SET enabled=? WHERE id=?",body.enabled(),id);
        if(body.password()!=null || Boolean.FALSE.equals(body.enabled())) hub.closeUser(id);
    }
}
