package local.chat;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static local.chat.Store.*;

@RestController
@RequestMapping("/api")
public class ChatController {
    private final Store s;
    private final History history;
    private final SocketHub hub;
    public ChatController(Store s,History history,SocketHub hub) { this.s=s; this.history=history; this.hub=hub; }
    public record TextInput(String clientId,String text) {}
    @GetMapping("/conversations") Object conversations(HttpServletRequest req) {
        String user=Auth.user(req);
        return decorate(s.rows("SELECT c.*,m.joined_seq FROM conversations c JOIN members m ON m.conversation_id=c.id WHERE m.user_id=? ORDER BY c.updated_at DESC",user),user);
    }
    @GetMapping("/admin/conversations") Object adminConversations(@RequestParam(defaultValue="") String q,@RequestParam(defaultValue="0") int page,HttpServletRequest req) {
        String user=Auth.user(req); s.admin(user);
        if(q.length()>80) throw ApiError.bad("搜索词过长");
        String term="%"+q.replace("!","!!").replace("%","!%").replace("_","!_")+"%";
        return decorate(s.rows("SELECT c.* FROM conversations c WHERE c.title LIKE ? ESCAPE '!' OR EXISTS(SELECT 1 FROM members m JOIN users u ON u.id=m.user_id WHERE m.conversation_id=c.id AND u.username LIKE ? ESCAPE '!') ORDER BY c.updated_at DESC LIMIT 100 OFFSET ?",term,term,Math.min(Math.max(page,0),10000)*100),null);
    }
    private List<Map<String,Object>> decorate(List<Map<String,Object>> rows,String user) {
        for(var row:rows) {
            var members=s.rows("SELECT u.id,u.username FROM members m JOIN users u ON u.id=m.user_id WHERE m.conversation_id=? ORDER BY u.username",str(row,"id"));
            row.put("MEMBER_COUNT",members.size());
            if("private".equals(str(row,"kind"))) row.put("TITLE",String.join(" ↔ ",members.stream().filter(m -> user==null || !str(m,"id").equals(user)).map(m -> str(m,"username")).toList()));
        }
        return rows;
    }
    @GetMapping("/conversations/{cid}/messages") Object messages(@PathVariable String cid,@RequestParam(defaultValue="9223372036854775807") long before,@RequestParam(defaultValue="-1") long after,@RequestParam(defaultValue="50") int limit,HttpServletRequest req) throws Exception {
        return history.page(Auth.user(req),cid,before,after,limit,false);
    }
    @GetMapping("/admin/conversations/{cid}/messages") Object adminMessages(@PathVariable String cid,@RequestParam(defaultValue="9223372036854775807") long before,@RequestParam(defaultValue="-1") long after,@RequestParam(defaultValue="50") int limit,HttpServletRequest req) throws Exception {
        return history.page(Auth.user(req),cid,before,after,limit,true);
    }
    @PostMapping("/conversations/{cid}/messages") Object send(@PathVariable String cid,@RequestBody TextInput input,HttpServletRequest req) throws Exception {
        History.Message m=history.send(Auth.user(req),cid,input.clientId(),input.text(),null); hub.message(m); return m;
    }
    @PostMapping("/conversations/{cid}/files") Object upload(@PathVariable String cid,@RequestParam("file") MultipartFile file,@RequestParam String clientId,HttpServletRequest req) throws Exception {
        String user=Auth.user(req); s.readable(user,cid,false);
        if(!clientId.matches("[a-zA-Z0-9_-]{8,80}")) throw ApiError.bad("无效消息标识");
        var previous=s.rows("SELECT * FROM messages WHERE conversation_id=? AND sender_id=? AND client_id=?",cid,user,clientId);
        if(!previous.isEmpty()) return history.read(previous.getFirst());
        if(file.getSize()>s.config.maxUploadBytes()) throw ApiError.bad("文件超过上传大小限制");
        String original=file.getOriginalFilename();
        if(original==null) original="附件";
        original=original.replace('\\','/'); original=original.substring(original.lastIndexOf('/')+1).replaceAll("[\\p{Cntrl}]","_");
        if(original.isBlank()) original="附件";
        if(original.length()>200) original=original.substring(original.length()-200);
        String fid=id(),stored=fid+storageSuffix(original);
        if(stored.getBytes(StandardCharsets.UTF_8).length>255) throw ApiError.bad("文件后缀过长，无法跨平台保存，请缩短后缀");
        Path root=s.config.uploadDir().toAbsolutePath().normalize(); Path path=root.resolve(stored);
        boolean inserted=false;
        try {
            file.transferTo(path);
            s.db.update("INSERT INTO attachments VALUES(?,?,?,?,?,?,?)",fid,cid,user,original,file.getSize(),stored,now()); inserted=true;
            var m=history.send(user,cid,clientId,"",s.one("SELECT * FROM attachments WHERE id=?",fid));
            if(!fid.equals(m.fileId())) { s.db.update("DELETE FROM attachments WHERE id=?",fid); Files.deleteIfExists(path); }
            hub.message(m); return m;
        } catch(Exception e) {
            // 若日志已写入但索引失败，保留附件，供重启恢复。
            if(!inserted) Files.deleteIfExists(path);
            throw e;
        }
    }
    static String storageSuffix(String filename) {
        int dot=filename.lastIndexOf('.');
        if(dot<=0 || dot==filename.length()-1) return "";
        String suffix=filename.substring(dot);
        String lower=filename.toLowerCase(Locale.ROOT);
        if(Set.of(".gz",".bz2",".xz",".zst",".lz",".lzma",".br").contains(suffix.toLowerCase(Locale.ROOT))
                && lower.substring(0,dot).endsWith(".tar")) suffix=filename.substring(dot-4);
        // 合法后缀保留原大小写；替换 Windows 不允许的字符，保持三个系统均可落盘。
        return suffix.replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]","_").replaceAll("[. ]+$","");
    }
    @GetMapping("/files/{id}") ResponseEntity<FileSystemResource> download(@PathVariable String id,HttpServletRequest req) throws Exception {
        String user=Auth.user(req); var attachment=s.one("SELECT * FROM attachments WHERE id=?",id);
        String cid=str(attachment,"conversation_id");
        var msg=s.one("SELECT seq FROM messages WHERE file_id=?",id);
        if(!s.isAdmin(user) && num(msg,"seq")<s.readable(user,cid,false)) throw ApiError.forbidden();
        Path root=s.config.uploadDir().toAbsolutePath().normalize(),path=root.resolve(str(attachment,"stored_name")).normalize();
        if(!path.startsWith(root) || !Files.isRegularFile(path)) throw new ApiError(HttpStatus.NOT_FOUND,"附件已被移除或存储目录不可用");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment().filename(str(attachment,"original_name"),StandardCharsets.UTF_8).build().toString())
            .header(HttpHeaders.CACHE_CONTROL,"no-store").contentLength(Files.size(path)).body(new FileSystemResource(path));
    }
}
