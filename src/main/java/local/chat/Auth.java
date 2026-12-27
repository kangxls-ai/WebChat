package local.chat;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import java.net.URI;

@Component
public class Auth extends OncePerRequestFilter {
    static final String USER="chatUser";
    final Store s;
    final java.util.concurrent.Semaphore uploads;
    public Auth(Store s) { this.s=s; uploads=new java.util.concurrent.Semaphore(Math.max(1,s.config.maxParallelUploads())); }
    static String user(HttpServletRequest request) {
        HttpSession session=request.getSession(false);
        if(session==null || session.getAttribute(USER)==null)
            throw new ApiError(org.springframework.http.HttpStatus.UNAUTHORIZED,"请先登录");
        return session.getAttribute(USER).toString();
    }
    @Override protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain) throws ServletException,IOException {
        String path=req.getRequestURI();
        res.setHeader("X-Content-Type-Options","nosniff");
        res.setHeader("X-Frame-Options","DENY");
        res.setHeader("Referrer-Policy","same-origin");
        res.setHeader("Content-Security-Policy","default-src 'self'; connect-src 'self' ws: wss:; img-src 'self' blob: data:; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; base-uri 'self'");
        if(!path.startsWith("/api/") && !path.equals("/ws")) { chain.doFilter(req,res); return; }
        res.setHeader("Cache-Control","no-store");
        try {
            if(!req.getMethod().equals("GET") && !req.getMethod().equals("HEAD")) {
                if(!"XMLHttpRequest".equals(req.getHeader("X-Requested-With"))) throw ApiError.forbidden();
            }
            String origin=req.getHeader("Origin");
            if(origin!=null) {
                URI uri;
                try { uri=URI.create(origin); } catch(Exception e) { throw ApiError.forbidden(); }
                String host=req.getHeader("Host");
                if(uri.getRawAuthority()==null || !uri.getRawAuthority().equalsIgnoreCase(host)) throw ApiError.forbidden();
            }
            if(!path.equals("/api/login")) {
                String id=user(req);
                var u=s.rows("SELECT enabled,password_hash FROM users WHERE id=?",id);
                if(u.isEmpty() || !Boolean.TRUE.equals(u.getFirst().get("ENABLED")) || !Store.str(u.getFirst(),"password_hash").equals(req.getSession().getAttribute("passwordStamp"))) {
                    req.getSession().invalidate(); throw new ApiError(org.springframework.http.HttpStatus.UNAUTHORIZED,"账号已禁用或登录已失效");
                }
            }
            if(req.getMethod().equals("POST") && path.endsWith("/files")) {
                if(!uploads.tryAcquire()) throw new ApiError(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,"上传任务已满，请稍后重试");
                try { chain.doFilter(req,res); } finally { uploads.release(); }
            } else chain.doFilter(req,res);
        } catch(ApiError e) {
            res.setStatus(e.status.value()); res.setContentType("application/json;charset=UTF-8");
            res.getWriter().write("{\"error\":\""+e.getMessage()+"\"}");
        }
    }
}
