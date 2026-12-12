package com.snsapp.api.auth;

import com.snsapp.api.common.ApiException;
import com.snsapp.api.user.User;
import com.snsapp.api.user.UserRepository;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * ログイン中の人を、Cookie に入ったアクセストークン(JWT、15分)で確かめる。
 * 切れたら、もう1つの Cookie のリフレッシュトークン(7日)と引き換えに作り直す(refresh)。
 * Cookie はどちらも HttpOnly(JavaScript から読めない)。AWS(https)では Secure も付ける。
 * 署名と期限に加えて、DB の「JWT の世代」と「ログアウトしたログイン」を見るので、期限前でも無効にできる
 */
@Component
public class CurrentUser {

    private static final Logger log = LoggerFactory.getLogger(CurrentUser.class);

    public static final String COOKIE_NAME = "SNS_TOKEN";
    public static final String REFRESH_COOKIE_NAME = "SNS_REFRESH";
    // リフレッシュトークンは、作り直し(/api/auth/refresh)とログアウト(/api/auth/logout)にだけ送らせる
    static final String REFRESH_COOKIE_PATH = "/api/auth";
    // 1つのリクエストの中で確かめ終わった人。RequestLogFilter がログに出す
    public static final String VERIFIED_KEY = CurrentUser.class.getName() + ".verified";
    private static final String EXPIRES_AT_KEY = CurrentUser.class.getName() + ".expiresAt";
    private static final String SESSION_KEY = CurrentUser.class.getName() + ".session";
    /**
     * アクセストークンの残り秒数。画面はこれを見て、切れる少し前に先回りして作り直す
     * (切れてから 401 を受けて作り直すと、そのたびにブラウザのコンソールにエラーが出るため)
     */
    public static final String EXPIRES_IN_HEADER = "X-Access-Token-Expires-In";
    private static final String EXPIRED = "ログインの有効期限が切れました。もう一度ログインしてください";
    static final int DEADLOCK_ATTEMPTS = 3;

    private final TokenService tokens;
    private final RefreshTokens refreshTokens;
    private final UserRepository users;
    private final RevokedSessionRepository revokedSessions;
    private final boolean secureCookie;

    public CurrentUser(TokenService tokens, RefreshTokens refreshTokens, UserRepository users,
                       RevokedSessionRepository revokedSessions,
                       @Value("${app.auth.cookie-secure}") boolean secureCookie) {
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
        this.users = users;
        this.revokedSessions = revokedSessions;
        this.secureCookie = secureCookie;
    }

    public String require(HttpServletRequest request) {
        if (request.getAttribute(VERIFIED_KEY) instanceof String verified) {
            return verified;
        }
        String token = readCookie(request, COOKIE_NAME);
        if (token == null) {
            throw ApiException.unauthorized("ログインが必要です");
        }
        TokenService.Verified verified = tokens.verify(token)
                .filter(this::stillValid)
                .orElseThrow(() -> ApiException.unauthorized(EXPIRED));
        request.setAttribute(VERIFIED_KEY, verified.userId());
        request.setAttribute(EXPIRES_AT_KEY, verified.expiresAt());
        request.setAttribute(SESSION_KEY, verified.sessionId());
        return verified.userId();
    }

    /** require() で確かめたアクセストークンの期限(WebSocket のつながりを、この時刻で閉じる) */
    public Instant expiresAt(HttpServletRequest request) {
        require(request);
        return (Instant) request.getAttribute(EXPIRES_AT_KEY);
    }

    /** この端末のログインの ID(JWT の sid)。ログイン中の端末の一覧で「この端末」に印を付ける */
    public String requireSessionId(HttpServletRequest request) {
        require(request);
        return (String) request.getAttribute(SESSION_KEY);
    }

    /**
     * 世代が今の値と同じで、ログアウトしていないログインか。
     * アカウントを消した人の JWT も、ユーザーが見つからないので断る
     */
    private boolean stillValid(TokenService.Verified verified) {
        boolean currentVersion = users.findById(verified.userId())
                .map(user -> user.getTokenVersion() == verified.version())
                .orElse(false);
        return currentVersion && !revokedSessions.existsById(verified.sessionId());
    }

    /** require() で確かめたアクセストークンの残り秒数を、応答のヘッダーで伝える(LoginInterceptor が呼ぶ) */
    void writeExpiresIn(HttpServletRequest request, HttpServletResponse response) {
        if (request.getAttribute(EXPIRES_AT_KEY) instanceof Instant expiresAt) {
            long seconds = Duration.between(tokens.now(), expiresAt).toSeconds();
            response.setHeader(EXPIRES_IN_HEADER, Long.toString(Math.max(seconds, 0)));
        }
    }

    /** ログインした人に、新しいログインのアクセストークンとリフレッシュトークンを Cookie で渡す */
    public void signIn(HttpServletRequest request, HttpServletResponse response, User user) {
        String sessionId = TokenService.newSessionId();
        writeAccessCookie(response, tokens.issue(user.getId(), sessionId, user.getTokenVersion()));
        String userAgent = request.getHeader(HttpHeaders.USER_AGENT);
        writeRefreshCookie(response, retryOnDeadlock(() -> refreshTokens.issue(user, sessionId, userAgent)),
                refreshTokens.ttl());
    }

    /**
     * リフレッシュトークンを新しいものと取り替え、アクセストークンも作り直す。
     * 少し前にほかのタブが取り替えたときは、何もしない(Cookie はもう新しい)。
     * 使えないときは Cookie を消して 401
     */
    public void refresh(HttpServletRequest request, HttpServletResponse response) {
        String token = readCookie(request, REFRESH_COOKIE_NAME);
        if (token == null) {
            throw ApiException.unauthorized("ログインが必要です");
        }
        RefreshTokens.Result result = retryOnDeadlock(
                () -> refreshTokens.rotate(token, request.getHeader(HttpHeaders.USER_AGENT)));
        if (result.rotated().isPresent()) {
            RefreshTokens.Rotated rotated = result.rotated().get();
            writeAccessCookie(response, tokens.issue(rotated.userId(), rotated.sessionId(), rotated.version()));
            writeRefreshCookie(response, rotated.token(), refreshTokens.ttl());
        } else if (result.failure() == RefreshTokens.Failure.INVALID) {
            clearCookie(response);
            throw ApiException.unauthorized(EXPIRED);
        }
    }

    /**
     * この端末のログインを終える。そのログインの ID を記録してアクセストークンを期限前でも使えなくし、
     * リフレッシュトークンも消す。ブラウザの Cookie も消す。ほかの端末のログインはそのまま。
     * アクセストークンが切れていても、リフレッシュトークンからログインを特定して終える
     */
    public void signOut(HttpServletRequest request, HttpServletResponse response) {
        Optional.ofNullable(readCookie(request, COOKIE_NAME))
                .flatMap(tokens::verify)
                .map(TokenService.Verified::sessionId)
                .or(() -> Optional.ofNullable(readCookie(request, REFRESH_COOKIE_NAME)).flatMap(refreshTokens::sessionOf))
                .ifPresent(sessionId -> retryOnDeadlock(() -> {
                    refreshTokens.revokeSession(sessionId);
                    return null;
                }));
        clearCookie(response);
    }

    /** 選んだログインを終える(ログイン中の端末の一覧から)。デッドロックならやり直す */
    void revoke(String sessionId) {
        retryOnDeadlock(() -> {
            refreshTokens.revokeSession(sessionId);
            return null;
        });
    }

    /**
     * 同じログインの取り替えとログアウトが同時に来ると、MySQL がデッドロックを見つけて片方を取り消すことがある。
     * 取り消された側はトランザクションごと無かったことになっているので、最初からやり直せばよい(MySQL の推奨どおり)
     */
    static <T> T retryOnDeadlock(Supplier<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= DEADLOCK_ATTEMPTS) {
                    throw e;
                }
                // どのくらい起きているかを CloudWatch Logs で見られるように残す
                log.warn("ログインの処理がデッドロックで取り消されたので、やり直します({}回目)", attempt);
            }
        }
    }

    /** ブラウザの Cookie を2つとも消す(期限0の空の Cookie を返す) */
    public void clearCookie(HttpServletResponse response) {
        writeCookie(response, COOKIE_NAME, "", "/", "Lax", Duration.ZERO);
        writeRefreshCookie(response, "", Duration.ZERO);
    }

    private static String readCookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (name.equals(cookie.getName()) && !cookie.getValue().isEmpty()) {
                return cookie.getValue();
            }
        }
        return null;
    }

    private void writeAccessCookie(HttpServletResponse response, String value) {
        writeCookie(response, COOKIE_NAME, value, "/", "Lax", tokens.ttl());
        response.setHeader(EXPIRES_IN_HEADER, Long.toString(tokens.ttl().toSeconds()));
    }

    // 画面から fetch で送るだけなので Strict にする(ほかのサイトから来たときは送らない)
    private void writeRefreshCookie(HttpServletResponse response, String value, Duration maxAge) {
        writeCookie(response, REFRESH_COOKIE_NAME, value, REFRESH_COOKIE_PATH, "Strict", maxAge);
    }

    private void writeCookie(HttpServletResponse response, String name, String value, String path, String sameSite,
                             Duration maxAge) {
        ResponseCookie cookie = ResponseCookie.from(name, value)
                .httpOnly(true)
                .secure(secureCookie)
                .sameSite(sameSite)
                .path(path)
                .maxAge(maxAge)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}
