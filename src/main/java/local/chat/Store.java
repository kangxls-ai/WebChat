package local.chat;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class Store {
    final JdbcTemplate db;
    final ChatProperties config;
    final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder(10);
    private final ReentrantLock[] locks = new ReentrantLock[128];
    public Store(JdbcTemplate db, ChatProperties config) {
        this.db = db; this.config = config;
        Arrays.setAll(locks, i -> new ReentrantLock());
    }
    ReentrantLock lock(String key) { return locks[(key.hashCode() & 0x7fffffff) % locks.length]; }
    static String id() { return UUID.randomUUID().toString(); }
    static long now() { return System.currentTimeMillis(); }
    @PostConstruct
    void init() throws Exception {
        if (config.adminPassword() == null || config.adminPassword().length() < 8 ||
            config.adminPassword().equals("CHANGE-ME-before-starting"))
            throw new IllegalStateException("请在外置配置中设置至少8位管理员密码，或设置 CHAT_ADMIN_PASSWORD 环境变量");
        username(config.adminUsername());
        password(config.adminPassword());
        if(config.historyMaxBytes() < 1024 || config.maxUploadBytes() < 1 || config.maxGroupMembers() < 2 || config.maxParallelUploads() < 1)
            throw new IllegalStateException("存储大小、并发上传数和群人数配置无效");
        Files.createDirectories(config.historyDir()); Files.createDirectories(config.uploadDir()); Files.createDirectories(config.tempDir());
        db.execute("CREATE TABLE IF NOT EXISTS users(id VARCHAR(36) PRIMARY KEY, username VARCHAR(32) UNIQUE NOT NULL, password_hash VARCHAR(100) NOT NULL, enabled BOOLEAN NOT NULL, admin BOOLEAN NOT NULL)");
        db.execute("CREATE TABLE IF NOT EXISTS conversations(id VARCHAR(36) PRIMARY KEY, kind VARCHAR(12) NOT NULL, title VARCHAR(80), owner_id VARCHAR(36), next_seq BIGINT DEFAULT 0, updated_at BIGINT NOT NULL)");
        db.execute("CREATE TABLE IF NOT EXISTS members(conversation_id VARCHAR(36), user_id VARCHAR(36), joined_seq BIGINT NOT NULL, PRIMARY KEY(conversation_id,user_id))");
        db.execute("CREATE INDEX IF NOT EXISTS member_user ON members(user_id, conversation_id)");
        db.execute("CREATE TABLE IF NOT EXISTS friend_requests(id VARCHAR(36) PRIMARY KEY, from_id VARCHAR(36), to_id VARCHAR(36), status VARCHAR(12), created_at BIGINT)");
        db.execute("CREATE TABLE IF NOT EXISTS friends(user_id VARCHAR(36), friend_id VARCHAR(36), conversation_id VARCHAR(36), PRIMARY KEY(user_id,friend_id))");
        db.execute("CREATE TABLE IF NOT EXISTS messages(id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36), seq BIGINT, sender_id VARCHAR(36), client_id VARCHAR(80), file_id VARCHAR(36), archive VARCHAR(180), record_offset BIGINT, record_length INT, created_at BIGINT, UNIQUE(conversation_id,seq), UNIQUE(conversation_id,sender_id,client_id))");
        db.execute("CREATE INDEX IF NOT EXISTS message_page ON messages(conversation_id,seq DESC)");
        db.execute("CREATE INDEX IF NOT EXISTS message_file ON messages(file_id)");
        db.execute("CREATE TABLE IF NOT EXISTS attachments(id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36), owner_id VARCHAR(36), original_name VARCHAR(255), size BIGINT, stored_name VARCHAR(255), created_at BIGINT)");
        Long storedNameLength=db.queryForObject("SELECT character_maximum_length FROM information_schema.columns WHERE table_schema='PUBLIC' AND table_name='ATTACHMENTS' AND column_name='STORED_NAME'",Long.class);
        if(storedNameLength!=null && storedNameLength<255) db.execute("ALTER TABLE attachments ALTER COLUMN stored_name VARCHAR(255)");
        var admin = rows("SELECT * FROM users WHERE id='admin'");
        String hash = admin.isEmpty() || !passwords.matches(config.adminPassword(), str(admin.getFirst(), "password_hash")) ? passwords.encode(config.adminPassword()) : str(admin.getFirst(), "password_hash");
        db.update("MERGE INTO users KEY(id) VALUES(?,?,?,?,?)", "admin", config.adminUsername(), hash, true, true);
    }
    List<Map<String,Object>> rows(String sql, Object... args) { return db.queryForList(sql, args); }
    Map<String,Object> one(String sql, Object... args) {
        var list = rows(sql, args); if(list.isEmpty()) throw ApiError.missing(); return list.getFirst();
    }
    static String str(Map<String,Object> row, String key) { var value = row.get(key.toUpperCase(Locale.ROOT)); return value == null ? null : value.toString(); }
    static long num(Map<String,Object> row, String key) { return ((Number)row.get(key.toUpperCase(Locale.ROOT))).longValue(); }
    Map<String,Object> user(String id) { return one("SELECT * FROM users WHERE id=?", id); }
    static Map<String,Object> publicUser(Map<String,Object> u) { return Map.of("id",str(u,"id"),"username",str(u,"username"),"admin",u.get("ADMIN"),"enabled",u.get("ENABLED")); }
    boolean isAdmin(String id) { return Boolean.TRUE.equals(user(id).get("ADMIN")); }
    void admin(String id) { if(!isAdmin(id)) throw ApiError.forbidden(); }
    long member(String user, String conversation) { return num(one("SELECT joined_seq FROM members WHERE user_id=? AND conversation_id=?",user,conversation),"joined_seq"); }
    long readable(String user, String conversation, boolean adminView) {
        if(adminView) { admin(user); one("SELECT id FROM conversations WHERE id=?",conversation); return 0; }
        var m=rows("SELECT joined_seq FROM members WHERE user_id=? AND conversation_id=?",user,conversation);
        if(m.isEmpty()) throw ApiError.forbidden(); return num(m.getFirst(),"joined_seq");
    }
    static String username(String s) {
        if(s==null || !s.matches("[\\p{L}\\p{N}_.-]{2,32}")) throw ApiError.bad("用户名需为2至32位中文、字母、数字、点、下划线或短横线"); return s;
    }
    static String password(String s) {
        if(s==null || s.length()<8 || s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)
            throw ApiError.bad("密码至少8个字符，UTF-8编码后不超过72字节");
        return s;
    }
}
