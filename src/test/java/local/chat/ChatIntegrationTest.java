package local.chat;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ChatIntegrationTest {
    static final Path ROOT;
    static { try { ROOT=Files.createTempDirectory("webchat-test-"); } catch(Exception e) {throw new RuntimeException(e);} }
    @DynamicPropertySource static void props(DynamicPropertyRegistry r) {
        r.add("chat.admin-password",()->"test-admin-123");
        r.add("spring.datasource.url",()->"jdbc:h2:mem:chat-tests;DB_CLOSE_DELAY=-1");
        r.add("chat.history-dir",()->ROOT.resolve("histories").toString());
        r.add("chat.upload-dir",()->ROOT.resolve("uploads").toString());
        r.add("chat.temp-dir",()->ROOT.resolve("temp").toString());
        r.add("spring.servlet.multipart.location",()->ROOT.resolve("temp").toString());
        r.add("chat.history-max-bytes",()->4096);
        r.add("chat.max-upload-bytes",()->1024);
    }
    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired Store store;
    @Autowired History history;
    String base(){return "http://127.0.0.1:"+port;}
    HttpClient client(){return HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).connectTimeout(java.time.Duration.ofSeconds(5)).build();}
    HttpResponse<String> call(HttpClient c,String method,String path,Object body) throws Exception {
        var b=HttpRequest.newBuilder(URI.create(base()+"/api"+path)).timeout(java.time.Duration.ofSeconds(30)).header("X-Requested-With","XMLHttpRequest");
        if(body!=null)b.header("Content-Type","application/json");
        return c.send(b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    JsonNode ok(HttpResponse<String> r) throws Exception {assertTrue(r.statusCode()>=200&&r.statusCode()<300,()->r.statusCode()+" "+r.body());return r.body().isEmpty()?json.nullNode():json.readTree(r.body());}
    HttpClient login(String name,String pass) throws Exception {var c=client();ok(call(c,"POST","/login",Map.of("username",name,"password",pass)));return c;}
    String create(HttpClient admin,String name) throws Exception {return ok(call(admin,"POST","/admin/users",Map.of("username",name,"password","password123"))).get("id").asText();}
    String friend(HttpClient a,HttpClient b,String bId) throws Exception {
        ok(call(a,"POST","/friend-requests",Map.of("userId",bId)));
        JsonNode req=ok(call(b,"GET","/friend-requests",null)).get(0);
        ok(call(b,"POST","/friend-requests/"+req.get("ID").asText()+"/answer",Map.of("accept",true)));
        return ok(call(a,"GET","/friends",null)).get(0).get("CONVERSATION_ID").asText();
    }
    JsonNode send(HttpClient c,String cid,String token,String text) throws Exception {return ok(call(c,"POST","/conversations/"+cid+"/messages",Map.of("clientId",token,"text",text)));}
    HttpResponse<String> upload(HttpClient c,String cid,String token,String filename,byte[] contents) throws Exception {
        String boundary="ChatBoundary12345";
        var out=new java.io.ByteArrayOutputStream();
        out.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\"clientId\"\r\n\r\n"+token+"\r\n--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\""+filename+"\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(contents);out.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.UTF_8));
        return c.send(HttpRequest.newBuilder(URI.create(base()+"/api/conversations/"+cid+"/files")).header("X-Requested-With","XMLHttpRequest").header("Content-Type","multipart/form-data; boundary="+boundary).POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray())).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test @Order(1) void completeWorkflowPermissionsRecoveryAndRolling() throws Exception {
        HttpClient admin=login("admin","test-admin-123");
        String aliceId=create(admin,"alice"),bobId=create(admin,"bob"),carolId=create(admin,"carol");
        HttpClient alice=login("alice","password123"),aliceSecond=login("alice","password123"),bob=login("bob","password123"),carol=login("carol","password123");
        assertEquals(403,call(alice,"GET","/admin/conversations",null).statusCode());
        assertEquals(403,alice.send(HttpRequest.newBuilder(URI.create(base()+"/api/logout")).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString()).statusCode());
        String cid=friend(alice,bob,bobId);
        assertEquals(400,upload(alice,cid,"oversize-file-01","large.bin",new byte[1025]).statusCode());
        assertEquals(403,call(carol,"GET","/conversations/"+cid+"/messages",null).statusCode());
        JsonNode first=send(alice,cid,"dedupe-token-01","你好，https://example.com\n<script>hello</script> <!-- -->");
        assertEquals(first.get("id"),send(alice,cid,"dedupe-token-01","重试").get("id"));
        assertEquals(1,ok(call(aliceSecond,"GET","/conversations/"+cid+"/messages",null)).size());
        JsonNode file=ok(upload(alice,cid,"file-token-001","test.txt","文件内容".getBytes(StandardCharsets.UTF_8)));
        String fileId=file.get("fileId").asText();
        assertEquals(fileId+".txt",Store.str(store.one("SELECT stored_name FROM attachments WHERE id=?",fileId),"stored_name"));
        var fileRequest=HttpRequest.newBuilder(URI.create(base()+"/api/files/"+fileId)).build();
        assertEquals("文件内容",bob.send(fileRequest,HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(403,carol.send(fileRequest,HttpResponse.BodyHandlers.ofString()).statusCode());
        var rangeRequest=HttpRequest.newBuilder(URI.create(base()+"/api/files/"+fileId)).header("Range","bytes=0-2").build();
        assertEquals(206,bob.send(rangeRequest,HttpResponse.BodyHandlers.ofString()).statusCode());
        friend(alice,carol,carolId);
        String group=ok(call(alice,"POST","/groups",Map.of("title","项目群","members",List.of(bobId)))).get("id").asText();
        send(alice,group,"group-old-0001","入群前消息");
        String oldFile=ok(upload(alice,group,"group-file-001","old.txt","older".getBytes())).get("fileId").asText();
        ok(call(alice,"POST","/groups/"+group+"/members",Map.of("userId",carolId)));
        send(bob,group,"group-new-0001","入群后消息");
        JsonNode carolHistory=ok(call(carol,"GET","/conversations/"+group+"/messages",null));
        assertEquals(1,carolHistory.size());assertEquals("入群后消息",carolHistory.get(0).get("text").asText());
        assertEquals(403,carol.send(HttpRequest.newBuilder(URI.create(base()+"/api/files/"+oldFile)).build(),HttpResponse.BodyHandlers.ofString()).statusCode());
        assertEquals(3,ok(call(admin,"GET","/admin/conversations/"+group+"/messages",null)).size());
        for(int i=0;i<12;i++)send(alice,cid,"roll-token-"+i,"滚动记录".repeat(40));
        Path folder=ROOT.resolve("histories/private/"+cid);
        List<Path> archives;
        try(var paths=Files.list(folder)){archives=paths.sorted().toList();}
        assertTrue(archives.size()>1);
        for(Path path:archives)assertTrue(Files.size(path)<=4096);
        // 模拟日志完整写入、索引未提交，以及末尾被中断的下一条写入。
        store.db.update("DELETE FROM messages WHERE id=?",first.get("id").asText());
        Path last=archives.getLast();long completeLength=Files.size(last);
        Files.writeString(last,"<!-- chat-record 500 -->\npartial",StandardOpenOption.APPEND);
        history.recover();assertEquals(completeLength,Files.size(last));
        JsonNode restored=ok(call(bob,"GET","/conversations/"+cid+"/messages?after=0&limit=100",null));
        assertEquals(14,restored.size());assertEquals(first.get("text"),restored.get(0).get("text"));
        ok(call(alice,"DELETE","/groups/"+group+"/members/"+carolId,null));
        assertEquals(403,call(carol,"GET","/conversations/"+group+"/messages",null).statusCode());
        ok(call(admin,"PATCH","/admin/users/"+bobId,Map.of("password","changed-pass-123")));
        assertEquals(401,call(bob,"GET","/me",null).statusCode());
        HttpClient bobNew=login("bob","changed-pass-123");
        ok(call(admin,"PATCH","/admin/users/"+bobId,Map.of("enabled",false)));
        assertEquals(401,call(bobNew,"GET","/me",null).statusCode());
        assertEquals(aliceId,ok(call(aliceSecond,"GET","/me",null)).get("user").get("id").asText());
    }

    @Test @Order(2) void fiftyOnlineClientsConcurrentGroupMessages() throws Exception {
        String hash=store.passwords.encode("load-password-123");String cid=Store.id();List<String> ids=new ArrayList<>();
        store.db.update("INSERT INTO conversations(id,kind,title,owner_id,updated_at) VALUES(?,'group','50人并发测试','load-0',?)",cid,Store.now());
        for(int i=0;i<50;i++){String id="load-"+i;ids.add(id);store.db.update("INSERT INTO users VALUES(?,?,?,?,?)",id,id,hash,true,false);store.db.update("INSERT INTO members VALUES(?,?,0)",cid,id);}
        List<HttpClient> clients;
        try(var authPool=Executors.newFixedThreadPool(4)) {
            List<Future<HttpClient>> tasks=new ArrayList<>();for(String id:ids)tasks.add(authPool.submit(()->login(id,"load-password-123")));
            clients=new ArrayList<>();for(var task:tasks)clients.add(task.get(60,TimeUnit.SECONDS));
        }
        store.db.update("INSERT INTO users VALUES('load-extra','load-extra',?,TRUE,FALSE)",hash);
        store.db.update("INSERT INTO friends VALUES('load-0','load-extra',?)",cid);
        assertEquals(400,call(clients.getFirst(),"POST","/groups/"+cid+"/members",Map.of("userId","load-extra")).statusCode());
        CountDownLatch ready=new CountDownLatch(50),allNotified=new CountDownLatch(50);
        java.util.concurrent.atomic.AtomicInteger notifications=new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicIntegerArray perClient=new java.util.concurrent.atomic.AtomicIntegerArray(50);
        List<WebSocket> sockets=new ArrayList<>();
        for(int i=0;i<clients.size();i++){int index=i;HttpClient client=clients.get(i);sockets.add(client.newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:"+port+"/ws"),new WebSocket.Listener(){
            public void onOpen(WebSocket socket){ready.countDown();socket.request(1);}
            public CompletionStage<?> onText(WebSocket socket,CharSequence data,boolean last){if(data.toString().contains("refresh")){notifications.incrementAndGet();if(perClient.getAndIncrement(index)==0)allNotified.countDown();}socket.request(1);return null;}
        }).get(10,TimeUnit.SECONDS));}
        assertTrue(ready.await(10,TimeUnit.SECONDS));
        long start=System.nanoTime();List<Long> durations=new ArrayList<>();
        try(var pool=Executors.newFixedThreadPool(50)){
            List<Future<Long>> tasks=new ArrayList<>();
            for(int i=0;i<50;i++){int index=i;tasks.add(pool.submit(()->{long t=System.nanoTime();send(clients.get(index),cid,"load-message-"+index,"并发消息 "+index);return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-t);}));}
            for(var task:tasks)durations.add(task.get(30,TimeUnit.SECONDS));
        }
        long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);Collections.sort(durations);
        assertEquals(50,ok(call(clients.getFirst(),"GET","/conversations/"+cid+"/messages?after=0&limit=100",null)).size());
        assertTrue(allNotified.await(10,TimeUnit.SECONDS),"每一个在线终端都应收到更新通知");
        try(var pool=Executors.newFixedThreadPool(8)) {
            var pulls=new ArrayList<Future<Integer>>();
            for(var client:clients)pulls.add(pool.submit(()->ok(call(client,"GET","/conversations/"+cid+"/messages?after=0&limit=100",null)).size()));
            for(var pull:pulls)assertEquals(50,pull.get(20,TimeUnit.SECONDS));
        }
        for(WebSocket socket:sockets){assertFalse(socket.isInputClosed());socket.sendClose(WebSocket.NORMAL_CLOSURE,"done");}
        String report="50个已登录WebSocket终端，同群同时发送50条消息；全部入库并写入Markdown。\n总耗时="+elapsed+"ms，HTTP确认p50="+durations.get(24)+"ms，p95="+durations.get(47)+"ms，max="+durations.getLast()+"ms；收到通知="+notifications.get()+"\n";
        Files.createDirectories(Path.of("build/reports"));Files.writeString(Path.of("build/reports/load-smoke.txt"),report);System.out.println(report);
    }

    @Test @Order(3) void uploadedFilesKeepTheirExtensionsOnDiskAndDownload() throws Exception {
        // 模拟旧版本字段长度，验证启动升级保留既有附件记录。
        store.db.execute("ALTER TABLE attachments ALTER COLUMN stored_name VARCHAR(80)");
        int oldAttachmentCount=store.db.queryForObject("SELECT COUNT(*) FROM attachments",Integer.class);
        store.init();
        assertEquals(255,store.db.queryForObject("SELECT character_maximum_length FROM information_schema.columns WHERE table_name='ATTACHMENTS' AND column_name='STORED_NAME'",Integer.class));
        assertEquals(oldAttachmentCount,store.db.queryForObject("SELECT COUNT(*) FROM attachments",Integer.class));
        HttpClient alice=login("alice","password123");
        String cid=ok(call(alice,"GET","/friends",null)).get(0).get("CONVERSATION_ID").asText();
        String[][] cases={{"photo.JPG",".JPG"},{"archive.TAR.GZ",".TAR.GZ"},{"README",""},{".env",""},{"report.final.PDF",".PDF"},{"notes.txt",".txt"},{"report."+"x".repeat(60),"."+"x".repeat(60)}};
        for(int i=0;i<cases.length;i++) {
            byte[] contents=("extension-check-"+i).getBytes(StandardCharsets.UTF_8);
            JsonNode message=ok(upload(alice,cid,"suffix-file-"+i,cases[i][0],contents));
            String fid=message.get("fileId").asText();
            var row=store.one("SELECT * FROM attachments WHERE id=?",fid);
            String stored=Store.str(row,"stored_name");
            assertEquals(fid+cases[i][1],stored);
            assertEquals(cases[i][0],message.get("fileName").asText());
            assertArrayEquals(contents,Files.readAllBytes(ROOT.resolve("uploads").resolve(stored)));
            var response=alice.send(HttpRequest.newBuilder(URI.create(base()+"/api/files/"+fid)).build(),HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200,response.statusCode()); assertArrayEquals(contents,response.body());
            assertEquals(cases[i][0],org.springframework.http.ContentDisposition.parse(response.headers().firstValue("Content-Disposition").orElseThrow()).getFilename());
        }
    }
}
