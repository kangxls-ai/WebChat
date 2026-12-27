package local.chat;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static local.chat.Store.*;

@RestController
@RequestMapping("/api")
public class SocialController {
    private final Store s;
    private final SocketHub hub;
    private final TransactionTemplate tx;
    public SocialController(Store s,SocketHub hub,TransactionTemplate tx) { this.s=s; this.hub=hub; this.tx=tx; }
    public record FriendInput(String userId) {}
    public record Answer(boolean accept) {}
    public record GroupInput(String title,List<String> members) {}
    @GetMapping("/friends") Object friends(HttpServletRequest req) {
        return s.rows("SELECT u.id,u.username,f.conversation_id FROM friends f JOIN users u ON u.id=f.friend_id WHERE f.user_id=? ORDER BY u.username",Auth.user(req));
    }
    @GetMapping("/friend-requests") Object requests(HttpServletRequest req) {
        String user=Auth.user(req);
        return s.rows("SELECT r.*,a.username AS from_name,b.username AS to_name FROM friend_requests r JOIN users a ON a.id=r.from_id JOIN users b ON b.id=r.to_id WHERE (r.from_id=? OR r.to_id=?) AND r.status='pending' ORDER BY r.created_at DESC LIMIT 100",user,user);
    }
    @PostMapping("/friend-requests") void request(@RequestBody FriendInput input,HttpServletRequest req) {
        String user=Auth.user(req),other=input.userId();
        if(other==null || other.equals(user)) throw ApiError.bad("不能添加自己为好友");
        if(!Boolean.TRUE.equals(s.user(other).get("ENABLED"))) throw ApiError.bad("用户已禁用");
        var lock=s.lock("friends"); lock.lock();
        try {
            if(!s.rows("SELECT * FROM friends WHERE user_id=? AND friend_id=?",user,other).isEmpty()) throw ApiError.bad("已经是好友");
            if(!s.rows("SELECT id FROM friend_requests WHERE status='pending' AND ((from_id=? AND to_id=?) OR (from_id=? AND to_id=?))",user,other,other,user).isEmpty()) throw ApiError.bad("已有待处理的好友申请");
            s.db.update("INSERT INTO friend_requests VALUES(?,?,?,?,?)",id(),user,other,"pending",now());
        } finally { lock.unlock(); }
        hub.changed(user,other);
    }
    @PostMapping("/friend-requests/{id}/answer") void answer(@PathVariable String id,@RequestBody Answer input,HttpServletRequest req) {
        String user=Auth.user(req); String other;
        var lock=s.lock("friends"); lock.lock();
        try {
            var request=s.one("SELECT * FROM friend_requests WHERE id=?",id);
            if(!str(request,"to_id").equals(user)) throw ApiError.forbidden();
            if(!str(request,"status").equals("pending")) throw ApiError.bad("申请已处理");
            other=str(request,"from_id");
            tx.executeWithoutResult(status -> {
                if(input.accept()) {
                    if(!Boolean.TRUE.equals(s.user(other).get("ENABLED"))) throw ApiError.bad("用户已禁用");
                    String cid=id();
                    s.db.update("INSERT INTO conversations(id,kind,updated_at) VALUES(?,'private',?)",cid,now());
                    s.db.update("INSERT INTO members VALUES(?,?,0)",cid,user); s.db.update("INSERT INTO members VALUES(?,?,0)",cid,other);
                    s.db.update("INSERT INTO friends VALUES(?,?,?)",user,other,cid); s.db.update("INSERT INTO friends VALUES(?,?,?)",other,user,cid);
                }
                s.db.update("UPDATE friend_requests SET status=? WHERE id=?",input.accept()?"accepted":"rejected",id);
            });
        } finally { lock.unlock(); }
        hub.changed(user,other);
    }
    @PostMapping("/groups") Object group(@RequestBody GroupInput input,HttpServletRequest req) {
        String user=Auth.user(req);
        if(input.title()==null || input.title().isBlank() || input.title().length()>80) throw ApiError.bad("群名称需为1至80个字符");
        Set<String> members=new HashSet<>(input.members()==null?List.of():input.members()); members.add(user);
        if(members.size()>s.config.maxGroupMembers()) throw ApiError.bad("群成员数量超过限制");
        for(String member:members) if(!member.equals(user)) requireFriend(user,member);
        String cid=id();
        tx.executeWithoutResult(status -> {
            s.db.update("INSERT INTO conversations(id,kind,title,owner_id,updated_at) VALUES(?,'group',?,?,?)",cid,input.title().strip(),user,now());
            for(String member:members) s.db.update("INSERT INTO members VALUES(?,?,0)",cid,member);
        });
        hub.notifyUsers(members,Map.of("type","refresh")); return Map.of("id",cid);
    }
    private void requireFriend(String user,String other) {
        if(other==null || s.rows("SELECT f.user_id FROM friends f JOIN users u ON u.id=f.friend_id WHERE f.user_id=? AND f.friend_id=? AND u.enabled=TRUE",user,other).isEmpty()) throw ApiError.bad("只能邀请已添加且启用的好友");
    }
    @GetMapping("/conversations/{cid}/members") Object members(@PathVariable String cid,HttpServletRequest req) {
        s.readable(Auth.user(req),cid,false);
        return s.rows("SELECT u.id,u.username,m.joined_seq FROM members m JOIN users u ON u.id=m.user_id WHERE m.conversation_id=? ORDER BY u.username",cid);
    }
    @PostMapping("/groups/{cid}/members") void invite(@PathVariable String cid,@RequestBody FriendInput input,HttpServletRequest req) {
        String user=Auth.user(req),other=input.userId(); requireFriend(user,other);
        var lock=s.lock(cid); lock.lock();
        try {
            var group=s.one("SELECT * FROM conversations WHERE id=? AND kind='group'",cid);
            if(!user.equals(str(group,"owner_id"))) throw ApiError.forbidden();
            if(!s.rows("SELECT user_id FROM members WHERE conversation_id=? AND user_id=?",cid,other).isEmpty()) throw ApiError.bad("该用户已在群中");
            if(s.db.queryForObject("SELECT COUNT(*) FROM members WHERE conversation_id=?",Integer.class,cid)>=s.config.maxGroupMembers()) throw ApiError.bad("群人数已达上限");
            s.db.update("INSERT INTO members VALUES(?,?,?)",cid,other,num(group,"next_seq")+1);
        } finally { lock.unlock(); }
        hub.changed(user,other);
    }
    @DeleteMapping("/groups/{cid}/members/{other}") void remove(@PathVariable String cid,@PathVariable String other,HttpServletRequest req) {
        String user=Auth.user(req); var lock=s.lock(cid); lock.lock();
        try {
            var group=s.one("SELECT * FROM conversations WHERE id=? AND kind='group'",cid);
            if(!user.equals(other) && !user.equals(str(group,"owner_id"))) throw ApiError.forbidden();
            if(other.equals(str(group,"owner_id"))) throw ApiError.bad("群主不能退出自己的群");
            s.db.update("DELETE FROM members WHERE conversation_id=? AND user_id=?",cid,other);
        } finally { lock.unlock(); }
        hub.notifyUsers(new HashSet<>(List.of(user,other)),Map.of("type","refresh"));
    }
}
