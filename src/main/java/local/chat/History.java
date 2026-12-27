package local.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static local.chat.Store.*;

@Component
public class History {
    public record Message(String id, String conversationId, long seq, String senderId, String sender,
                          String clientId, long time, String text, String fileId, String fileName, Long fileSize) {}
    private record Position(String path, long offset, int length) {}
    private static final byte[] END = "\n<!-- end-record -->\n".getBytes(StandardCharsets.UTF_8);
    private final Store s;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Map<String,Integer> volumes = new ConcurrentHashMap<>();
    private final Map<String,Message> recent = Collections.synchronizedMap(new LinkedHashMap<>(512,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,Message> entry) { return size()>512; }
    });
    private volatile boolean failed;
    public History(Store s, ObjectMapper json, TransactionTemplate tx) { this.s=s; this.json=json; this.tx=tx; }
    @PostConstruct
    void recover() throws Exception {
        recent.clear();
        // 完整记录才建立索引；仅允许自动截断最后一个卷末尾的半条记录。
        try(var paths=Files.walk(s.config.historyDir())) {
            var files=paths.filter(p -> p.getFileName().toString().matches("\\d{6}\\.md")).sorted().toList();
            for(Path path:files) {
                String cid=path.getParent().getFileName().toString();
                int volume=Integer.parseInt(path.getFileName().toString().substring(0,6));
                volumes.merge(cid,volume,Math::max);
            }
            for(Path path:files) recoverFile(path);
        }
        Path root=s.config.historyDir().toAbsolutePath().normalize();
        for(var row:s.rows("SELECT DISTINCT archive FROM messages")) {
            Path path=root.resolve(str(row,"archive")).normalize();
            if(!path.startsWith(root) || !Files.isRegularFile(path)) throw new IOException("聊天索引引用的文件不存在，请检查目录配置或恢复备份："+str(row,"archive"));
        }
    }
    private void recoverFile(Path path) throws Exception {
        String cid=path.getParent().getFileName().toString();
        int volume=Integer.parseInt(path.getFileName().toString().substring(0,6));
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"rw")) {
            while(file.getFilePointer()<file.length()) {
                long start=file.getFilePointer();
                String header=file.readLine();
                try {
                    if(header==null || !header.matches("<!-- chat-record [0-9]+ -->")) throw new IOException("记录头损坏");
                    int size=Integer.parseInt(header.substring(17,header.length()-4));
                    if(size<1 || size>s.config.historyMaxBytes()) throw new IOException("记录长度损坏");
                    byte[] payload=new byte[size]; file.readFully(payload);
                    byte[] end=new byte[END.length]; file.readFully(end);
                    if(!Arrays.equals(end,END)) throw new IOException("缺少记录结尾");
                    String body=new String(payload,StandardCharsets.UTF_8);
                    int jsonEnd=body.indexOf(" -->\n");
                    Message message=json.readValue(body.substring(5,jsonEnd),Message.class);
                    if(!message.conversationId().equals(cid)) throw new IOException("会话目录不匹配");
                    Position position=new Position(relative(path),start+header.length()+1+5,
                        body.substring(5,jsonEnd).getBytes(StandardCharsets.UTF_8).length);
                    var existing=s.rows("SELECT * FROM messages WHERE id=?",message.id());
                    if(existing.isEmpty()) index(message,position);
                    else if(!position.path().equals(str(existing.getFirst(),"archive")) || position.offset()!=num(existing.getFirst(),"record_offset") || position.length()!=num(existing.getFirst(),"record_length"))
                        throw new IOException("索引与Markdown位置不一致，请从备份恢复或重新建立索引");
                    s.db.update("UPDATE conversations SET next_seq=GREATEST(next_seq,?),updated_at=GREATEST(updated_at,?) WHERE id=?",message.seq(),message.time(),cid);
                } catch(Exception e) {
                    // 已完成但内容损坏不可静默删除；半写入记录只在末卷修复。
                    if(volume==volumes.get(cid) && (e instanceof EOFException || file.getFilePointer()==file.length() && (header==null || !header.matches("<!-- chat-record [0-9]+ -->")))) {
                        file.setLength(start);
                        org.slf4j.LoggerFactory.getLogger(History.class).warn("已截断未完成的聊天记录 {} offset={}",path,start);
                        break;
                    }
                    throw new IOException("聊天记录损坏，停止启动以保护数据："+path+" offset="+start,e);
                }
            }
            int removed=s.db.update("DELETE FROM messages WHERE archive=? AND record_offset>=?",relative(path),file.length());
            if(removed>0) org.slf4j.LoggerFactory.getLogger(History.class).warn("已移除未完整落盘的尾部索引 {} count={}",path,removed);
        }
    }
    String relative(Path path) { return s.config.historyDir().relativize(path).toString().replace('\\','/'); }
    private Position append(Message message, String kind) throws Exception {
        String raw=json.writeValueAsString(message).replace("<","\\u003c").replace(">","\\u003e").replace("&","\\u0026");
        String readable="## "+java.time.Instant.ofEpochMilli(message.time())+" · "+message.sender()+" · #"+message.seq()+"\n\n";
        readable+=message.fileId()==null ? "> "+message.text().replace("\n","\n> ")+"\n" : "> 附件："+message.fileName()+"（"+message.fileSize()+" 字节，ID: "+message.fileId()+"）\n";
        byte[] payload=("<!-- "+raw+" -->\n\n"+readable).getBytes(StandardCharsets.UTF_8);
        byte[] header=("<!-- chat-record "+payload.length+" -->\n").getBytes(StandardCharsets.UTF_8);
        int total=header.length+payload.length+END.length;
        if(total>s.config.historyMaxBytes()) throw ApiError.bad("单条消息超过聊天记录文件大小限制");
        Path dir=s.config.historyDir().resolve(kind).resolve(message.conversationId()); Files.createDirectories(dir);
        int volume=volumes.getOrDefault(message.conversationId(),1);
        Path path=dir.resolve(String.format("%06d.md",volume));
        if(Files.exists(path) && Files.size(path)+total>s.config.historyMaxBytes()) path=dir.resolve(String.format("%06d.md",++volume));
        volumes.put(message.conversationId(),volume);
        long start=Files.exists(path)?Files.size(path):0;
        try(FileChannel channel=FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.WRITE)) {
            channel.position(start);
            ByteBuffer bytes=ByteBuffer.allocate(total).put(header).put(payload).put(END); bytes.flip();
            try {
                while(bytes.hasRemaining()) channel.write(bytes);
                if(s.config.forceHistoryWrites()) channel.force(true);
            } catch(IOException e) { channel.truncate(start); throw e; }
        }
        return new Position(relative(path),start+header.length+5,raw.getBytes(StandardCharsets.UTF_8).length);
    }
    private void index(Message m,Position p) {
        s.db.update("INSERT INTO messages VALUES(?,?,?,?,?,?,?,?,?,?)",m.id(),m.conversationId(),m.seq(),m.senderId(),m.clientId(),m.fileId(),p.path(),p.offset(),p.length(),m.time());
    }
    Message read(Map<String,Object> row) throws IOException {
        Message cached=recent.get(str(row,"id")); if(cached!=null) return cached;
        Path root=s.config.historyDir().toAbsolutePath().normalize();
        Path path=root.resolve(str(row,"archive")).normalize(); if(!path.startsWith(root)) throw new IOException("无效记录路径");
        byte[] bytes=new byte[(int)num(row,"record_length")];
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"r")) { file.seek(num(row,"record_offset")); file.readFully(bytes); }
        Message message=json.readValue(bytes,Message.class); recent.put(message.id(),message); return message;
    }
    Message send(String user,String cid,String clientId,String text,Map<String,Object> attachment) throws Exception {
        if(clientId==null || !clientId.matches("[a-zA-Z0-9_-]{8,80}")) throw ApiError.bad("缺少有效消息标识");
        if(attachment==null && (text==null || text.isBlank() || text.length()>16000)) throw ApiError.bad("消息不能为空，且最多16000个字符");
        var lock=s.lock(cid); lock.lock();
        try {
            if(failed) throw new ApiError(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,"存储异常，请管理员重启并检查记录");
            s.readable(user,cid,false);
            var existing=s.rows("SELECT * FROM messages WHERE conversation_id=? AND sender_id=? AND client_id=?",cid,user,clientId);
            if(!existing.isEmpty()) return read(existing.getFirst());
            var c=s.one("SELECT * FROM conversations WHERE id=?",cid);
            Message m=new Message(id(),cid,num(c,"next_seq")+1,user,str(s.user(user),"username"),clientId,now(),attachment==null?text:"",
                attachment==null?null:str(attachment,"id"),attachment==null?null:str(attachment,"original_name"),attachment==null?null:num(attachment,"size"));
            Position p;
            try { p=append(m,str(c,"kind")); }
            catch(ApiError e) { throw e; }
            catch(Exception e) { failed=true; throw e; }
            try {
                tx.executeWithoutResult(status -> {
                    index(m,p);
                    s.db.update("UPDATE conversations SET next_seq=?,updated_at=? WHERE id=?",m.seq(),m.time(),cid);
                });
            } catch(Exception e) { failed=true; throw e; }
            recent.put(m.id(),m);
            return m;
        } finally { lock.unlock(); }
    }
    List<Message> page(String user,String cid,long before,long after,int limit,boolean adminView) throws IOException {
        long joined=s.readable(user,cid,adminView);
        int size=Math.max(1,Math.min(100,limit));
        boolean forward=after>=0;
        var rows=s.rows("SELECT * FROM messages WHERE conversation_id=? AND seq>=? AND seq"+(forward?">?":"<?")+" ORDER BY seq "+(forward?"ASC":"DESC")+" LIMIT ?",cid,joined,forward?after:before,size);
        var result=new ArrayList<Message>(); for(var row:rows) result.add(read(row));
        if(!forward) Collections.reverse(result); return result;
    }
}
