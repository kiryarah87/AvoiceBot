import android.app.SearchableInfo;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import java.io.*;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * voiceBot app-search service. Runs as root via app_process on the Android side:
 *   CLASSPATH=/data/local/voicebot/vbsearch.dex app_process /system/bin VbSearch 8788
 * GET /health
 * GET /apps                      -> all searchable providers found on the box
 * GET /search?q=..&apps=k1,k2&limit=8&timeout=6000  -> JSON results with open intents
 * GET /control?action=media|seek|status|volume|subtitles|key  -> player control (media sessions / key events)
 * Search endpoints are read-only: only queries search-suggestion content providers (the same thing USearch does).
 */
public class VbSearch {
  static final Map<String, String[]> KNOWN = new LinkedHashMap<>(); // pkg -> {key, label}
  static {
    KNOWN.put("com.seena.app", new String[]{"seena", "Seena"});
    KNOWN.put("mobi.zona", new String[]{"zona", "Zona"});
    KNOWN.put("org.smarttube.stable", new String[]{"smarttube", "SmartTube"});
    KNOWN.put("ru.kinopoisk.tv", new String[]{"kinopoisk", "Кинопоиск"});
    KNOWN.put("ru.tiardev.kinotrend", new String[]{"kinotrend", "KinoTrend"});
    KNOWN.put("ru.yourok.num", new String[]{"num", "NUM"});
    KNOWN.put("top.rootu.lampa", new String[]{"lampa", "Lampa"});
    KNOWN.put("com.vk.tv", new String[]{"vk", "VK Видео"});
    KNOWN.put("com.lazycatsoftware.lmd", new String[]{"lmd", "LazyMedia"});
  }
  // searchables whose declared authority does not exist; real provider found during research
  static final Map<String, String> AUTH_OVERRIDE = new HashMap<>();
  static { AUTH_OVERRIDE.put("ru.zona.app.android.tv.search", "mobi.zona.TvSearchProvider"); }

  static class Prov {
    String key, label, pkg, auth, path, selection, action, data; ComponentName activity;
  }

  static Object am;
  static Method getExt, removeExt;
  static volatile List<Prov> provCache; static volatile long provTime;

  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 8788;
    am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
    for (Method m : am.getClass().getMethods()) {
      if (m.getName().equals("getContentProviderExternal")) getExt = m;
      if (m.getName().equals("removeContentProviderExternalAsUser")) removeExt = m;
    }
    try { context(); } catch (Throwable t) { System.out.println("control: context init " + t); }
    Thread oa = new Thread(VbSearch::openAssist, "open-assist"); oa.setDaemon(true); oa.start();
    ServerSocket ss = new ServerSocket();
    ss.setReuseAddress(true);
    ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
    System.out.println("VbSearch listening on 127.0.0.1:" + port);
    ExecutorService pool = Executors.newCachedThreadPool();
    while (true) {
      Socket s = ss.accept();
      pool.execute(() -> { try { handle(s); } catch (Throwable t) { t.printStackTrace(); } finally { try { s.close(); } catch (IOException e) {} } });
    }
  }

  static void handle(Socket s) throws Exception {
    s.setSoTimeout(15000);
    BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
    String line = in.readLine();
    if (line == null) return;
    String l; while ((l = in.readLine()) != null && !l.isEmpty()) {}
    String[] parts = line.split(" ");
    String target = parts.length > 1 ? parts[1] : "/";
    String path = target, qs = "";
    int qi = target.indexOf('?'); if (qi >= 0) { path = target.substring(0, qi); qs = target.substring(qi + 1); }
    Map<String, String> p = new HashMap<>();
    for (String kv : qs.split("&")) { if (kv.isEmpty()) continue; int e = kv.indexOf('=');
      String k = URLDecoder.decode(e < 0 ? kv : kv.substring(0, e), "UTF-8"); String v = e < 0 ? "" : URLDecoder.decode(kv.substring(e + 1), "UTF-8"); p.put(k, v); }
    String body; int code = 200;
    try {
      if (path.equals("/health")) body = "{\"ok\":true}";
      else if (path.equals("/apps")) body = appsJson();
      else if (path.equals("/search")) body = search(p.getOrDefault("q", ""), p.getOrDefault("apps", ""),
          Integer.parseInt(p.getOrDefault("limit", "8")), Long.parseLong(p.getOrDefault("timeout", "6000")));
      else if (path.equals("/control")) body = control(p);
      else if (path.equals("/history/resolve")) {
        String vid = p.getOrDefault("video_id", "").trim();
        body = ytId(vid) ? historyResolveId(vid) : historyResolve(p.getOrDefault("title", ""));
      }
      else if (path.equals("/history/apps")) {
        body = historyAppsJson();
      }
      else if (path.equals("/zona/resolve")) {
        body = zonaResolve(p.getOrDefault("title", ""));
      }
      else { code = 404; body = "{\"error\":\"not found\"}"; }
    } catch (Throwable t) { code = 500; body = "{\"error\":" + js(String.valueOf(t)) + "}"; }
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    OutputStream out = s.getOutputStream();
    out.write(("HTTP/1.1 " + code + " OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    out.write(b); out.flush();
  }

  @SuppressWarnings("unchecked")
  static synchronized List<Prov> providers() throws Exception {
    if (provCache != null && System.currentTimeMillis() - provTime < 600000) return provCache;
    IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "search");
    Object sm = Class.forName("android.app.ISearchManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    List<SearchableInfo> list = (List<SearchableInfo>) sm.getClass().getMethod("getSearchablesInGlobalSearch").invoke(sm);
    List<Prov> out = new ArrayList<>();
    for (SearchableInfo si : list) {
      if (si.getSuggestAuthority() == null) continue;
      Prov pr = new Prov();
      pr.activity = si.getSearchActivity();
      pr.pkg = si.getSuggestPackage() != null ? si.getSuggestPackage() : pr.activity.getPackageName();
      String[] kl = KNOWN.get(pr.activity.getPackageName());
      pr.key = kl != null ? kl[0] : pr.activity.getPackageName();
      pr.label = kl != null ? kl[1] : pr.activity.getPackageName();
      pr.auth = AUTH_OVERRIDE.getOrDefault(si.getSuggestAuthority(), si.getSuggestAuthority());
      pr.path = si.getSuggestPath();
      pr.selection = si.getSuggestSelection();
      pr.action = si.getSuggestIntentAction();
      pr.data = si.getSuggestIntentData();
      out.add(pr);
    }
    provCache = out; provTime = System.currentTimeMillis();
    return out;
  }

  static String appsJson() throws Exception {
    StringBuilder sb = new StringBuilder("{\"apps\":[");
    boolean first = true;
    for (Prov p : providers()) {
      if (!first) sb.append(','); first = false;
      sb.append("{\"key\":").append(js(p.key)).append(",\"label\":").append(js(p.label)).append(",\"package\":").append(js(p.activity.getPackageName()))
        .append(",\"authority\":").append(js(p.auth)).append(",\"selection\":").append(js(p.selection)).append(",\"activity\":").append(js(p.activity.flattenToShortString())).append('}');
    }
    return sb.append("]}").toString();
  }

  static String search(String q, String apps, int limit, long timeout) throws Exception {
    Set<String> want = new HashSet<>(Arrays.asList(apps.split(",")));
    List<Prov> sel = new ArrayList<>();
    for (Prov p : providers()) if (apps.isEmpty() || want.contains(p.key) || want.contains(p.activity.getPackageName())) sel.add(p);
    ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, sel.size()));
    Map<Prov, Future<String>> fs = new LinkedHashMap<>();
    long t0 = System.currentTimeMillis();
    for (Prov p : sel) fs.put(p, ex.submit(() -> queryProv(p, q, limit, t0 + timeout)));
    StringBuilder sb = new StringBuilder("{\"query\":").append(js(q)).append(",\"apps\":[");
    boolean first = true;
    for (Map.Entry<Prov, Future<String>> e : fs.entrySet()) {
      Prov p = e.getKey(); String res; String err = null; long left = Math.max(1, t0 + timeout + 300 - System.currentTimeMillis());
      try { res = e.getValue().get(left, TimeUnit.MILLISECONDS); } catch (TimeoutException te) { res = "[]"; err = "timeout"; e.getValue().cancel(true); }
      catch (ExecutionException ee) { res = "[]"; err = String.valueOf(ee.getCause()); }
      if (!first) sb.append(','); first = false;
      sb.append("{\"key\":").append(js(p.key)).append(",\"label\":").append(js(p.label)).append(",\"error\":").append(js(err)).append(",\"results\":").append(res).append('}');
    }
    ex.shutdownNow();
    return sb.append("],\"ms\":").append(System.currentTimeMillis() - t0).append('}').toString();
  }

  static String queryProv(Prov p, String q, int limit, long deadline) throws Exception {
    String err = null;
    for (int attempt = 0; attempt < 3 && System.currentTimeMillis() < deadline; attempt++) {
      try {
        String r = queryOnce(p, q, limit);
        if (r != null && !r.equals("[]")) return r;
        if (r != null && attempt >= 1) return r;
      } catch (Throwable t) { err = String.valueOf(t.getCause() != null ? t.getCause() : t); }
      Thread.sleep(400);
    }
    if (err != null) throw new Exception(err);
    return "[]";
  }

  static String col(Cursor c, String name) {
    int i = c.getColumnIndex(name); if (i < 0) return null;
    int t = c.getType(i); if (t == 0 || t == 4) return null;
    String v = c.getString(i); return (v == null || v.trim().isEmpty()) ? null : v.trim();
  }

  static String queryOnce(Prov p, String q, int limit) throws Exception {
    Uri.Builder ub = new Uri.Builder().scheme("content").authority(p.auth);
    if (p.path != null) ub.appendEncodedPath(p.path);
    ub.appendPath("search_suggest_query");
    if (p.selection == null) ub.appendPath(q);
    ub.appendQueryParameter("limit", String.valueOf(limit));
    Uri uri = ub.build();
    IBinder token = new Binder();
    Object holder = getExt.getParameterTypes().length == 4 ? getExt.invoke(am, p.auth, 0, token, "*cmd*") : getExt.invoke(am, p.auth, 0, token);
    if (holder == null) throw new Exception("no provider " + p.auth);
    Object provider = holder.getClass().getField("provider").get(holder);
    Cursor cur = null;
    try {
      Bundle extras = new Bundle();
      if (p.selection != null) { extras.putString("android:query-arg-sql-selection", p.selection); extras.putStringArray("android:query-arg-sql-selection-args", new String[]{q}); }
      Method qm = null; for (Method m : provider.getClass().getMethods()) if (m.getName().equals("query")) { qm = m; break; }
      int uid = Process.myUid();
      cur = (Cursor) qm.invoke(provider, AttributionSource.class.getConstructor(int.class, String.class, String.class).newInstance(uid, uid == 0 ? "root" : "com.android.shell", null), uri, null, extras, null);
      if (cur == null) return "[]";
      StringBuilder sb = new StringBuilder("["); int n = 0;
      while (cur.moveToNext() && n < limit) {
        String title = col(cur, "suggest_text_1"); if (title == null) continue;
        String sub = col(cur, "suggest_text_2");
        String img = col(cur, "suggest_result_card_image"); if (img == null) img = col(cur, "suggest_icon_1");
        if (img != null && !img.startsWith("http")) img = null;
        String year = col(cur, "suggest_production_year");
        String action = col(cur, "suggest_intent_action"); if (action == null) action = p.action; if (action == null) action = Intent.ACTION_VIEW;
        String data = col(cur, "suggest_intent_data"); if (data == null) data = p.data;
        String dataId = col(cur, "suggest_intent_data_id");
        if (dataId != null) data = (data == null ? "content://" + p.auth : data) + "/" + Uri.encode(dataId);
        String extra = col(cur, "suggest_intent_extra_data");
        Intent it = new Intent(action);
        it.setComponent(p.activity);
        if (data != null) it.setData(Uri.parse(data));
        if (extra != null) it.putExtra("intent_extra_data_key", extra);
        it.putExtra("user_query", q); it.putExtra("query", q);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        String intentUri = it.toUri(Intent.URI_INTENT_SCHEME);
        String viewUrl = null;
        if (Intent.ACTION_VIEW.equals(action) && data != null && !data.startsWith("content:")) viewUrl = data;
        if (n > 0) sb.append(',');
        sb.append("{\"title\":").append(js(title)).append(",\"subtitle\":").append(js(sub)).append(",\"image\":").append(js(img))
          .append(",\"year\":").append(js(year)).append(",\"action\":").append(js(action)).append(",\"data\":").append(js(data))
          .append(",\"viewUrl\":").append(js(viewUrl)).append(",\"intentUri\":").append(js(intentUri)).append('}');
        n++;
      }
      return sb.append(']').toString();
    } finally {
      if (cur != null) try { cur.close(); } catch (Throwable t) {}
      try { if (removeExt != null) removeExt.invoke(am, p.auth, token, 0); } catch (Throwable t) {}
    }
  }

  /**
   * Stopgap until the chat app can start intent: URIs itself. The app (1.1.1) only does ACTION_VIEW on openUrl,
   * so for cards whose openUrl is an intent: URI it logs "No activity for intent:..." (tag VoiceBot).
   * We pick that up and start the intent as root, but ONLY if it targets one of the system's searchable
   * activities (the same activities USearch opens), then hide the chat panel.
   */
  static void openAssist() {
    while (true) {
      try {
        long started = System.currentTimeMillis();
        java.lang.Process lc = Runtime.getRuntime().exec(new String[]{"logcat", "-v", "raw", "-s", "VoiceBot:W"});
        BufferedReader r = new BufferedReader(new InputStreamReader(lc.getInputStream(), StandardCharsets.UTF_8));
        String line; String last = null; long lastAt = 0;
        while ((line = r.readLine()) != null) {
          if (System.currentTimeMillis() - started < 2000) continue; // skip backlog
          int i = line.indexOf("No activity for intent:");
          if (i < 0) continue;
          String uri = line.substring(i + "No activity for ".length());
          int sp = uri.indexOf(" package="); if (sp > 0) uri = uri.substring(0, sp);
          uri = uri.trim();
          if (uri.equals(last) && System.currentTimeMillis() - lastAt < 3000) continue;
          last = uri; lastAt = System.currentTimeMillis();
          try {
            Intent it = Intent.parseUri(uri, Intent.URI_INTENT_SCHEME);
            boolean ok = false;
            if (it.getComponent() != null && it.getSelector() == null)
              for (Prov p : providers()) if (p.activity.equals(it.getComponent())) ok = true;
            if (!ok) { System.out.println("open-assist: refused " + uri); continue; }
            it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            String clean = it.toUri(Intent.URI_INTENT_SCHEME);
            Runtime.getRuntime().exec(new String[]{"am", "start", "--user", "0", clean}).waitFor();
            Runtime.getRuntime().exec(new String[]{"am", "broadcast", "-a", "dev.voicebot.tv.action.HIDE", "-p", "dev.voicebot.tv"}).waitFor();
            System.out.println("open-assist: started " + clean);
          } catch (Throwable t) { System.out.println("open-assist: error " + t); }
        }
        lc.destroy();
      } catch (Throwable t) { System.out.println("open-assist loop: " + t); }
      try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // ---------------------------------------------------------------------------------------------
  // GET /control : player control (added for voiceBot 1.1.8; updated for Android 14 media_session + UPlayer VOI-10/11)
  //   action=media&cmd=play|pause|play-pause|stop|next|previous
  //   action=seek&delta_ms=<+-int> | &to_ms=<int>   [&step_ms=<int>]
  //   action=status
  //   action=volume&dir=up|down|mute|unmute&steps=<n>
  //   action=subtitles&on=1|0
  //   action=key&code=<keycode>&repeat=<n>
  // Always HTTP 200; errors are {"ok":false,"reason":"..."}.
  // ---------------------------------------------------------------------------------------------
  static final int SH_TIMEOUT_MS = 2500;
  static final Object CTRL_LOCK = new Object();
  static volatile Object sysCtx;            // android.content.Context (system context), or null
  static volatile boolean ctxTried;
  static volatile String ctxError;
  static volatile long lastSeekStepMs = 10000;
  static volatile boolean p_stepOverride;

  // Per-call logging state (only touched inside CTRL_LOCK)
  static String logFgPkg;
  static String logTargetPkg;
  static String logMethod;

  static String nowStamp() {
    return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new java.util.Date());
  }

  static String err(String reason) { return "{\"ok\":false,\"reason\":" + js(reason) + "}"; }

  static long lng(Map<String, String> p, String k, long def) throws Exception {
    String v = p.get(k); if (v == null || v.trim().isEmpty()) return def;
    try { return Long.parseLong(v.trim()); } catch (NumberFormatException e) { throw new Exception("bad " + k + ": " + v); }
  }

  static String control(Map<String, String> p) {
    synchronized (CTRL_LOCK) { return controlLocked(p); }
  }

  static String controlLocked(Map<String, String> p) {
    String action = p.getOrDefault("action", "").trim();
    long t0 = android.os.SystemClock.uptimeMillis();
    logFgPkg = null;
    logTargetPkg = null;
    logMethod = null;
    String res;
    try {
      switch (action) {
        case "media": res = ctlMedia(p.getOrDefault("cmd", "").trim()); break;
        case "seek": res = ctlSeek(p); break;
        case "status": res = ctlStatus(); break;
        case "volume": res = ctlVolume(p); break;
        case "subtitles": res = "{\"ok\":false,\"reason\":\"unsupported\"}"; break;
        case "key": res = ctlKey(p); break;
        default: res = err("unknown action: " + action); break;
      }
    } catch (Throwable t) {
      Throwable c = t.getCause() != null ? t.getCause() : t;
      res = err(action + " failed: " + c);
    }
    long dt = android.os.SystemClock.uptimeMillis() - t0;
    System.out.println("[" + nowStamp() + "] /control action=" + action
        + " params=" + p
        + " fg=" + logFgPkg
        + " target=" + logTargetPkg
        + " method=" + logMethod
        + " dt=" + dt + "ms"
        + " res=" + res);
    return res;
  }

  // ---- system context / sessions -------------------------------------------------------------
  static Object context() {
    if (ctxTried) return sysCtx;
    synchronized (CTRL_LOCK) {
      if (ctxTried) return sysCtx;
      try {
        try { android.os.Looper.prepareMainLooper(); } catch (Throwable ignore) {}
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object t = null;
        try { t = at.getMethod("currentActivityThread").invoke(null); } catch (Throwable ignore) {}
        if (t == null) t = at.getMethod("systemMain").invoke(null);
        Object c = at.getMethod("getSystemContext").invoke(t);
        if (c == null) throw new Exception("getSystemContext returned null");
        sysCtx = c;
      } catch (Throwable e) {
        ctxError = String.valueOf(e.getCause() != null ? e.getCause() : e);
        System.out.println("[" + nowStamp() + "] control: no system context: " + ctxError);
      }
      ctxTried = true;
      return sysCtx;
    }
  }

  static Object call(Object o, String m, Object... a) throws Exception {
    Throwable last = null;
    for (Method mm : o.getClass().getMethods()) {
      if (mm.getName().equals(m) && mm.getParameterTypes().length == a.length) {
        try { return mm.invoke(o, a); }
        catch (java.lang.reflect.InvocationTargetException ite) { throw new Exception(ite.getCause() != null ? ite.getCause() : ite); }
        catch (IllegalArgumentException iae) { last = iae; } // wrong overload, try next
      }
    }
    if (last != null) throw new Exception(last);
    throw new NoSuchMethodException(o.getClass().getName() + "." + m + "/" + a.length);
  }

  static class Sess {
    Object ctl;        // android.media.session.MediaController (or null)
    Object binderCtl;  // android.media.session.ISessionController (fallback)
    String pkg;
    int state = -1;
    long pos = -1, upd = 0;
    float speed = 1f;
    long actions = 0;
    long duration = -1;
    String title;
    boolean playing() { return state == 3 || state == 4 || state == 5 || state == 6; }
    long position() {
      if (pos < 0) return -1;
      long p = pos;
      if (playing() && upd > 0) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now > upd) p += (long) ((now - upd) * (speed == 0f ? 1f : speed));
      }
      if (duration > 0 && p > duration) p = duration;
      return Math.max(0, p);
    }
  }

  static volatile Object ismCached;
  static volatile Method ismGetSessionsCached;
  static volatile boolean sessionApiDown;

  static Object getISessionManager() throws Exception {
    if (ismCached != null) return ismCached;
    Class<?> sm = Class.forName("android.os.ServiceManager");
    android.os.IBinder b = (android.os.IBinder) sm.getMethod("getService", String.class).invoke(null, "media_session");
    if (b == null) throw new Exception("ServiceManager.getService(media_session) returned null");
    Class<?> stub = Class.forName("android.media.session.ISessionManager$Stub");
    Object ism = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
    if (ism == null) throw new Exception("ISessionManager.Stub.asInterface returned null");
    ismGetSessionsCached = ism.getClass().getMethod("getSessions", android.content.ComponentName.class, int.class);
    ismCached = ism;
    return ism;
  }

  static void populateSessFromController(Sess s, Object c) {
    try { s.pkg = (String) call(c, "getPackageName"); } catch (Throwable ignore) {}
    try {
      Object ps = call(c, "getPlaybackState");
      if (ps != null) {
        s.state = (Integer) call(ps, "getState");
        s.pos = (Long) call(ps, "getPosition");
        s.upd = (Long) call(ps, "getLastPositionUpdateTime");
        s.speed = (Float) call(ps, "getPlaybackSpeed");
        s.actions = (Long) call(ps, "getActions");
      }
    } catch (Throwable ignore) {}
    try {
      Object md = call(c, "getMetadata");
      if (md != null) {
        try { s.duration = (Long) call(md, "getLong", "android.media.metadata.DURATION"); if (s.duration <= 0) s.duration = -1; } catch (Throwable ignore) {}
        try {
          CharSequence t = (CharSequence) call(md, "getText", "android.media.metadata.TITLE");
          if (t == null || t.length() == 0) t = (CharSequence) call(md, "getText", "android.media.metadata.DISPLAY_TITLE");
          if (t != null && t.length() > 0) s.title = t.toString();
        } catch (Throwable ignore) {}
        if (s.title == null) try {
          Object d = call(md, "getDescription");
          CharSequence t = (CharSequence) call(d, "getTitle");
          if (t != null && t.length() > 0) s.title = t.toString();
        } catch (Throwable ignore) {}
      }
    } catch (Throwable ignore) {}
  }

  /**
   * Active non-system sessions via direct ISessionManager binder (works on Android 14 app_process
   * where MediaSessionManager.mService is null). Best first: PLAYING first, then framework order.
   */
  @SuppressWarnings("unchecked")
  static List<Sess> sessions() {
    List<Sess> out = new ArrayList<>();
    if (sessionApiDown) return out;
    Object ctx = context();
    for (int attempt = 0; attempt < 2; attempt++) {
      try {
        Object ism = getISessionManager();
        List<android.media.session.MediaSession.Token> tokens =
            (List<android.media.session.MediaSession.Token>) ismGetSessionsCached.invoke(ism, null, 0);
        if (tokens == null) return out;
        for (android.media.session.MediaSession.Token tok : tokens) {
          if (tok == null) continue;
          Sess s = new Sess();
          try { s.binderCtl = tok.getClass().getMethod("getBinder").invoke(tok); } catch (Throwable ignore) {}
          if (ctx instanceof android.content.Context) {
            try { s.ctl = new android.media.session.MediaController((android.content.Context) ctx, tok); } catch (Throwable ignore) {}
          }
          Object reader = s.ctl != null ? s.ctl : s.binderCtl;
          if (reader == null) continue;
          populateSessFromController(s, reader);
          if (isSystemSession(s.pkg)) continue;
          out.add(s);
        }
        break;
      } catch (Throwable e) {
        ismCached = null;
        ismGetSessionsCached = null;
        if (attempt == 1) {
          Throwable c = e.getCause() != null ? e.getCause() : e;
          System.out.println("[" + nowStamp() + "] control: ISessionManager unavailable (" + c + "); using dumpsys");
          if (c instanceof ClassNotFoundException || c instanceof NoSuchMethodException) sessionApiDown = true;
        }
      }
    }
    List<Sess> sorted = new ArrayList<>();
    for (Sess s : out) if (s.playing()) sorted.add(s);
    for (Sess s : out) if (!s.playing()) sorted.add(s);
    return sorted;
  }

  static boolean transport(Sess s, String m, Object... a) {
    if (s.ctl != null) {
      try { call(call(s.ctl, "getTransportControls"), m, a); return true; } catch (Throwable e) {
        System.out.println("[" + nowStamp() + "] control: MediaController.transport " + m + " failed: " + e);
      }
    }
    // Direct ISessionController binder fallback
    if (s.binderCtl != null) {
      try {
        String bm = m;
        if ("skipToNext".equals(m)) bm = "next";
        else if ("skipToPrevious".equals(m)) bm = "previous";
        if ("seekTo".equals(bm) && a.length == 1) {
          call(s.binderCtl, "seekTo", "android", a[0]);
          return true;
        } else if (a.length == 0) {
          call(s.binderCtl, bm, "android");
          return true;
        }
      } catch (Throwable e) {
        System.out.println("[" + nowStamp() + "] control: ISessionController." + m + " failed: " + e);
      }
    }
    return false;
  }

  // ---- foreground-first target selection -------------------------------------------------------
  static boolean isSystemSession(String pkg) {
    return pkg == null || pkg.startsWith("com.android.") || pkg.equals("android");
  }

  static boolean isOverlayOrVoicePkg(String pkg) {
    return pkg != null && (pkg.equals("dev.voicebot.tv")
        || pkg.equals("com.google.android.katniss")
        || pkg.equals("com.google.android.googlequicksearchbox"));
  }

  static boolean isKnownPlayer(String pkg) {
    if (pkg == null) return false;
    if (pkg.equals("com.uapplication.uplayer")
        || pkg.equals("org.smarttube.stable")
        || pkg.equals("com.teamsmart.videomanager.tv")
        || pkg.equals("com.liskovsoft.smarttubetv.beta")
        || pkg.equals("com.liskovsoft.smarttubetv")
        || pkg.equals("com.google.android.youtube.tv")
        || pkg.equals("com.google.android.youtube")
        || pkg.equals("top.rootu.lampa")
        || pkg.equals("com.lampa.app")
        || pkg.equals("net.gtvbox.videoplayer")
        || pkg.equals("org.videolan.vlc")
        || pkg.equals("com.mxtech.videoplayer.ad")
        || pkg.equals("com.mxtech.videoplayer.pro")
        || pkg.equals("is.xyz.mpv")
        || pkg.equals("com.brouken.player")
        || pkg.equals("org.xbmc.kodi")
        || pkg.equals("tv.twitch.android.app")
        || pkg.equals("com.netflix.ninja")
        || pkg.equals("com.netflix.mediaclient")
        || pkg.equals("ru.kinopoisk")
        || pkg.equals("mobi.zona")
        || pkg.equals("ru.kinopoisk.tv")) return true;
    String l = pkg.toLowerCase(Locale.ROOT);
    return l.contains("uplayer") || l.contains("smarttube") || l.contains("smartyoutubetv") || l.contains("vimu");
  }

  static class Target {
    String fgPkg;
    String pkg;
    Sess sess;
    Dump dump;
    boolean sessionlessFg;
  }

  /**
   * Resolves which player to control:
   * 1. If a known player is in the foreground (topResumedActivity, or visible beneath voiceBot/Katniss),
   *    ALWAYS target it: use its MediaSession if it has one, otherwise treat it as a sessionless
   *    foreground player (never fall back to a stale background session like TotalCommander/SmartTube!).
   * 2. Otherwise, pick the best active non-system MediaSession (PLAYING first, then matching fg, then first).
   * 3. Otherwise, fall back to dumpsys media_session.
   */
  static Target resolveTarget() {
    Target t = new Target();
    String[] fgInfo = foregroundPackages();
    String top = fgInfo[0];
    String fgPlayer = fgInfo[1]; // non-null if top or visible-under-overlay is a known player
    t.fgPkg = top;
    logFgPkg = top;

    List<Sess> sessList = sessions();
    if (fgPlayer != null) {
      Sess matched = null;
      for (Sess s : sessList) {
        if (fgPlayer.equals(s.pkg)) {
          if (matched == null || (!matched.playing() && s.playing())) matched = s;
        }
      }
      t.pkg = fgPlayer;
      if (matched != null) {
        t.sess = matched;
        t.sessionlessFg = false;
      } else {
        t.sessionlessFg = true;
      }
      logTargetPkg = t.pkg;
      return t;
    }

    if (!sessList.isEmpty()) {
      Sess chosen = null;
      // Prefer any actively playing session (foreground or background audio/video).
      for (Sess s : sessList) {
        if (s.playing()) { chosen = s; break; }
      }
      // Otherwise only pick a session owned by the foreground app; never a stale
      // background paused session (e.g. TotalCommander) while on the launcher.
      if (chosen == null && top != null) {
        for (Sess s : sessList) {
          if (top.equals(s.pkg)) { chosen = s; break; }
        }
      }
      if (chosen != null) {
        t.sess = chosen;
        t.pkg = chosen.pkg;
        logTargetPkg = t.pkg;
        return t;
      }
    }

    Dump d = dumpSessions(top, fgPlayer);
    if (d != null) {
      t.dump = d;
      t.pkg = d.pkg;
    } else if (top != null && !isSystemSession(top)) {
      t.pkg = top;
    }
    logTargetPkg = t.pkg;
    return t;
  }

  // ---- shell with timeout ----------------------------------------------------------------------
  static class Sh { int code = -1; String out = ""; boolean timeout; }

  static Sh sh(long timeoutMs, String... cmd) {
    Sh r = new Sh();
    java.lang.Process pr = null;
    try {
      pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
      final java.lang.Process fp = pr;
      final StringBuilder sb = new StringBuilder();
      Thread rd = new Thread(() -> { try (InputStream is = fp.getInputStream()) { byte[] b = new byte[8192]; int n; while ((n = is.read(b)) > 0) synchronized (sb) { if (sb.length() < 400000) sb.append(new String(b, 0, n, StandardCharsets.UTF_8)); } } catch (Throwable ignore) {} });
      rd.setDaemon(true); rd.start();
      if (!pr.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) { r.timeout = true; pr.destroyForcibly(); }
      else r.code = pr.exitValue();
      rd.join(500);
      synchronized (sb) { r.out = sb.toString(); }
    } catch (Throwable t) { r.out = String.valueOf(t); if (pr != null) try { pr.destroyForcibly(); } catch (Throwable ignore) {} }
    return r;
  }

  static boolean keyevents(int code, int repeat) {
    List<String> cmd = new ArrayList<>(); cmd.add("input"); cmd.add("keyevent");
    for (int i = 0; i < repeat; i++) cmd.add(String.valueOf(code));
    Sh r = sh(SH_TIMEOUT_MS + 100L * repeat, cmd.toArray(new String[0]));
    return !r.timeout && r.code == 0 && !r.out.toLowerCase(Locale.ROOT).contains("error");
  }

  /** True if dumpsys media_session says no app currently owns the media buttons. */
  static boolean mediaButtonSessionNull() {
    Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "media_session");
    for (String raw : r.out.split("\n")) {
      String line = raw.trim();
      if (line.startsWith("Media button session is ")) {
        String b = line.substring("Media button session is ".length()).trim();
        return b.isEmpty() || b.equals("null") || isSystemSession(b.split("/")[0].trim());
      }
    }
    return false;
  }

  static boolean dispatch(String cmd) {
    if (mediaButtonSessionNull()) { System.out.println("[" + nowStamp() + "] control: dispatch " + cmd + " skipped: Media button session is null"); return false; }
    Sh r = sh(SH_TIMEOUT_MS, "cmd", "media_session", "dispatch", cmd);
    String o = r.out.toLowerCase(Locale.ROOT);
    return !r.timeout && r.code == 0 && !o.contains("error") && !o.contains("unknown") && !o.contains("usage")
        && !o.contains("media button session is null");
  }

  static Integer uidOfPackage(String pkg) {
    if (pkg == null) return null;
    Sh r = sh(SH_TIMEOUT_MS, "cmd", "package", "list", "packages", "-U", pkg);
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("package:" + java.util.regex.Pattern.quote(pkg) + "\\s+uid:(\\d+)").matcher(r.out);
    if (m.find()) return Integer.parseInt(m.group(1));
    for (String line : r.out.split("\n")) {
      line = line.trim();
      if (line.startsWith("package:" + pkg + " ")) {
        int i = line.indexOf("uid:");
        if (i >= 0) try { return Integer.parseInt(line.substring(i + 4).trim()); } catch (Exception ignore) {}
      }
    }
    return null;
  }

  /**
   * Playback state of a package from a dumpsys audio snapshot: "started" if any of its players is started,
   * "paused" if one is paused/stopped and none started, null if it has no player.
   */
  static String audioStateFromDump(String dumpOut, int uid) {
    boolean paused = false;
    java.util.regex.Pattern pu = java.util.regex.Pattern.compile("u/pid:" + uid + "/\\d+\\s+state:(\\w+)");
    for (String raw : dumpOut.split("\n")) {
      if (!raw.contains("AudioPlaybackConfiguration") || raw.contains("(not logged)")) continue;
      java.util.regex.Matcher m = pu.matcher(raw);
      if (!m.find()) continue;
      String st = m.group(1);
      if (st.equals("started")) return "started";
      if (st.equals("paused") || st.equals("stopped")) paused = true;
    }
    return paused ? "paused" : null;
  }

  static String audioState(String pkg) {
    Integer uid = uidOfPackage(pkg);
    if (uid == null) return null;
    Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "audio");
    return audioStateFromDump(r.out, uid);
  }

  /**
   * True if dumpsys audio's Audio Focus stack currently has a voice/assistant/transient focus holder
   * (e.g. com.google.android.katniss) other than targetPkg.
   */
  static boolean voiceHoldsAudioFocus(String dumpOut, String targetPkg) {
    boolean inStack = false;
    for (String raw : dumpOut.split("\n")) {
      String line = raw.trim();
      if (line.startsWith("Audio Focus stack entries")) { inStack = true; continue; }
      if (!inStack) continue;
      if (line.startsWith("No external focus policy") || line.startsWith("Notify on duck")
          || line.startsWith("Events log:") || line.startsWith("Multi Audio Focus")) break;
      if (line.isEmpty()) continue;
      String low = line.toLowerCase(Locale.ROOT);
      if (low.contains("katniss") || low.contains("googlequicksearchbox")
          || low.contains("voicebot") || low.contains("speech")) return true;
      if (low.contains("gain_transient") && (targetPkg == null || !line.contains(targetPkg))) return true;
    }
    return false;
  }

  /**
   * play/pause/stop for a player without a media session (e.g. UPlayer): key 85, direction chosen from
   * dumpsys audio, with Katniss audio-focus race handling so a temporary pause while the mic was open
   * does not fool us into thinking the player is already paused.
   */
  static String sessionlessToggle(String cmd, String pkg) {
    Integer uid = uidOfPackage(pkg);
    String st = null;
    if (uid != null) {
      long waitStart = android.os.SystemClock.uptimeMillis();
      long maxWaitMs = 1500L;
      long focusClearAt = -1L;
      while (true) {
        Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "audio");
        st = audioStateFromDump(r.out, uid);
        boolean voiceFocus = voiceHoldsAudioFocus(r.out, pkg);
        long elapsed = android.os.SystemClock.uptimeMillis() - waitStart;

        if (cmd.equals("pause") || cmd.equals("stop")) {
          // If player is already actively playing, pause immediately!
          if ("started".equals(st)) break;
          // If Katniss/voice still holds focus, keep waiting for release + player auto-resume.
          if (voiceFocus) {
            focusClearAt = -1L;
          } else {
            if (focusClearAt < 0) focusClearAt = elapsed;
            // After voice focus is clear, wait up to 900ms (or 1500ms total) for player to auto-resume
            // before trusting that it was genuinely paused by the user.
            if (elapsed - focusClearAt >= 900L || elapsed >= maxWaitMs) break;
          }
          if (elapsed >= maxWaitMs) break;
          sleepMs(150);
        } else if (cmd.equals("play")) {
          if (!voiceFocus || elapsed >= maxWaitMs) break;
          sleepMs(150);
        } else {
          break;
        }
      }
    }

    boolean send;
    if (cmd.equals("play-pause")) send = true;
    else if (cmd.equals("play")) send = !"started".equals(st);
    else send = !"paused".equals(st); // pause, stop
    if (st == null && !cmd.equals("play-pause")) {
      send = true;
    }
    if (!send) {
      logMethod = "noop";
      return "{\"ok\":true,\"method\":\"noop\",\"state\":" + js(st) + ",\"package\":" + js(pkg) + "}";
    }
    sleepMs(60);
    boolean ok = injectKey(85);
    sleepMs(700);
    String after = uid != null ? audioStateFromDump(sh(SH_TIMEOUT_MS, "dumpsys", "audio").out, uid) : null;
    if (!ok) {
      logMethod = "key85-err";
      return err("play/pause key injection failed");
    }
    logMethod = "keys";
    if (st != null && after != null && after.equals(st))
      return "{\"ok\":false,\"reason\":\"player did not change state\",\"state\":" + js(after) + ",\"package\":" + js(pkg) + "}";
    return "{\"ok\":true,\"method\":\"key85\",\"state\":" + js(after) + (st == null ? ",\"approx\":true" : "") + ",\"package\":" + js(pkg) + "}";
  }

  // ---- dumpsys fallback ------------------------------------------------------------------------
  static class Dump { String pkg; int state = -1; long pos = -1, upd = -1; float speed = 1f; long actions = -1; long duration = -1; String title; boolean any; }

  static Dump dumpSessions() {
    String[] fg = foregroundPackages();
    return dumpSessions(fg[0], fg[1]);
  }

  static Dump dumpSessions(String top, String fgPlayer) {
    Dump best = null, first = null, btn = null;
    String btnPkg = null;
    List<Dump> all = new ArrayList<>();
    Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "media_session");
    Dump cur = null;
    for (String raw : r.out.split("\n")) {
      String line = raw.trim();
      if (line.startsWith("Media button session is ")) {
        String b = line.substring("Media button session is ".length()).trim();
        int sl = b.indexOf('/'); if (sl > 0) btnPkg = b.substring(0, sl).trim();
        continue;
      }
      if (line.startsWith("package=")) {
        cur = new Dump(); cur.any = true; cur.pkg = line.substring(8).trim();
        all.add(cur);
        if (first == null && !isSystemSession(cur.pkg)) first = cur;
        if (btn == null && btnPkg != null && btnPkg.equals(cur.pkg)) btn = cur;
        continue;
      }
      if (cur == null) continue;
      if (line.startsWith("state=PlaybackState")) {
        java.util.regex.Matcher m;
        { int i0 = line.indexOf("{state="); if (i0 >= 0) { int j = i0 + 7; while (j < line.length() && !Character.isDigit(line.charAt(j)) && line.charAt(j) != ',' && line.charAt(j) != '}') j++; int k = j; while (k < line.length() && Character.isDigit(line.charAt(k))) k++; if (k > j) cur.state = Integer.parseInt(line.substring(j, k)); } }
        m = java.util.regex.Pattern.compile("position=(-?\\d+)").matcher(line); if (m.find()) cur.pos = Long.parseLong(m.group(1));
        m = java.util.regex.Pattern.compile("updated=(\\d+)").matcher(line); if (m.find()) cur.upd = Long.parseLong(m.group(1));
        m = java.util.regex.Pattern.compile("speed=([\\d.-]+)").matcher(line); if (m.find()) try { cur.speed = Float.parseFloat(m.group(1)); } catch (Exception ignore) {}
        m = java.util.regex.Pattern.compile("actions=(\\d+)").matcher(line); if (m.find()) cur.actions = Long.parseLong(m.group(1));
        if (cur.state == 3 && !isSystemSession(cur.pkg) && best == null) best = cur;
      } else if (line.startsWith("metadata:")) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("description=(.*)$").matcher(line);
        if (m.find()) { String d = m.group(1).trim(); if (!d.equals("null")) { int c = d.indexOf(", "); cur.title = c > 0 ? d.substring(0, c) : d; } }
      }
    }
    lastDump = all;
    lastBtnPkg = btnPkg;
    // ALWAYS prioritize foreground known player ahead of any stale background session!
    if (fgPlayer != null) {
      for (Dump d : all) if (fgPlayer.equals(d.pkg)) return d;
      Dump d = new Dump(); d.any = true; d.pkg = fgPlayer; d.state = -1;
      return d;
    }
    if (best != null) return best;
    if (top != null && !isSystemSession(top)) {
      for (Dump d : all) if (top.equals(d.pkg)) return d;
    }
    return null;
  }

  static volatile List<Dump> lastDump = new ArrayList<>();
  static volatile String lastBtnPkg;

  /**
   * Returns [topResumedPackage, foregroundKnownPlayer].
   * If topResumedPackage is a known player, foregroundKnownPlayer == topResumedPackage.
   * If topResumedPackage is voiceBot/Katniss overlay, scans resumed/visible activities for a known player.
   */
  static String[] foregroundPackages() {
    Sh r = sh(SH_TIMEOUT_MS, "dumpsys", "activity", "activities");
    String top = null;
    String fallback = null;
    String visiblePlayer = null;
    java.util.regex.Pattern actPat = java.util.regex.Pattern.compile("\\su(\\d+)\\s+([A-Za-z0-9_.]+)/");
    for (String raw : r.out.split("\n")) {
      String line = raw.trim();
      boolean isTop = line.startsWith("topResumedActivity=");
      boolean isResumed = line.startsWith("mResumedActivity") || line.startsWith("ResumedActivity:");
      if (isTop || isResumed) {
        java.util.regex.Matcher m = actPat.matcher(line);
        if (m.find()) {
          String pkg = m.group(2);
          if (isTop && top == null) top = pkg;
          if (!isTop && fallback == null) fallback = pkg;
          if (visiblePlayer == null && isKnownPlayer(pkg)) visiblePlayer = pkg;
        }
      } else if (visiblePlayer == null && line.contains("ActivityRecord{") && (line.contains("state=RESUMED") || line.contains("state=PAUSED"))) {
        java.util.regex.Matcher m = actPat.matcher(line);
        if (m.find() && isKnownPlayer(m.group(2))) visiblePlayer = m.group(2);
      }
    }
    if (top == null) top = fallback;
    String fgPlayer = null;
    if (isKnownPlayer(top)) fgPlayer = top;
    else if (isOverlayOrVoicePkg(top) && visiblePlayer != null) fgPlayer = visiblePlayer;
    return new String[]{top, fgPlayer};
  }

  static String resolveTargetFgPlayer() {
    return foregroundPackages()[1];
  }

  static String topResumedPackage() {
    return foregroundPackages()[0];
  }

  // ---- paced key injection (v1.2.5) ------------------------------------------------------------
  static volatile Object imGlobal; static volatile Method imInject; static volatile boolean imFailed;

  static boolean injectKey(int code) {
    try {
      if (imGlobal == null && !imFailed) {
        synchronized (CTRL_LOCK) {
          if (imGlobal == null) {
            try {
              Class<?> g = Class.forName("android.hardware.input.InputManagerGlobal");
              Object o = g.getMethod("getInstance").invoke(null);
              imInject = g.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
              imGlobal = o;
            } catch (Throwable t) {
              Class<?> c = Class.forName("android.hardware.input.InputManager");
              imGlobal = c.getMethod("getInstance").invoke(null);
              imInject = c.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
            }
          }
        }
      }
      if (imGlobal == null) return keyevents(code, 1);
      long t = android.os.SystemClock.uptimeMillis();
      android.view.KeyEvent d = new android.view.KeyEvent(t, t, 0, code, 0);
      android.view.KeyEvent u = new android.view.KeyEvent(android.os.SystemClock.uptimeMillis(), android.os.SystemClock.uptimeMillis(), 1, code, 0);
      int src = (code == 21 || code == 22 || code == 23) ? android.view.InputDevice.SOURCE_DPAD : android.view.InputDevice.SOURCE_KEYBOARD;
      d.setSource(src); u.setSource(src);
      boolean a = (Boolean) imInject.invoke(imGlobal, d, 2); // WAIT_FOR_FINISH
      boolean b = (Boolean) imInject.invoke(imGlobal, u, 2);
      return a && b;
    } catch (Throwable e) {
      System.out.println("[" + nowStamp() + "] control: inject " + code + " failed: " + e);
      imFailed = imGlobal == null;
      return keyevents(code, 1);
    }
  }

  static void sleepMs(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignore) {} }

  /** Per-package seek behaviour for players without a media session. */
  static class SeekProfile {
    final boolean showFirst;   // first DPAD press only reveals the controls / seek bar
    final long gapMs;          // pause between presses
    final boolean commitCenter;// DPAD_CENTER applies the scrub preview
    final long commitDelayMs;
    final long stepMs;         // ms per press
    SeekProfile(boolean showFirst, long gapMs, boolean commitCenter, long commitDelayMs, long stepMs) {
      this.showFirst = showFirst; this.gapMs = gapMs; this.commitCenter = commitCenter;
      this.commitDelayMs = commitDelayMs; this.stepMs = stepMs;
    }
  }
  static final SeekProfile SEEK_DEFAULT = new SeekProfile(false, 120, false, 0, 10000);
  static final Map<String, SeekProfile> SEEK_PROFILES = new HashMap<>();
  static {
    // UPlayer: DPAD_RIGHT/LEFT moves a scrub preview and DPAD_CENTER commits it.
    SEEK_PROFILES.put("com.uapplication.uplayer", new SeekProfile(true, 120, true, 300, 10000));
  }
  static SeekProfile profileFor(String pkg) {
    SeekProfile p = pkg == null ? null : SEEK_PROFILES.get(pkg);
    return p != null ? p : SEEK_DEFAULT;
  }

  static long dumpPosition(Dump d) {
    if (d == null || d.pos < 0) return -1;
    long p = d.pos;
    if (d.state == 3 && d.upd > 0) { long now = android.os.SystemClock.elapsedRealtime(); if (now > d.upd) p += (long) ((now - d.upd) * (d.speed == 0f ? 1f : d.speed)); }
    return Math.max(0, p);
  }

  // ---- actions ---------------------------------------------------------------------------------
  static String ctlMedia(String cmd) {
    int key;
    String tc;
    switch (cmd) {
      case "play": key = 126; tc = "play"; break;
      case "pause": key = 127; tc = "pause"; break;
      case "play-pause": key = 85; tc = null; break;
      case "stop": key = 86; tc = "stop"; break;
      case "next": key = 87; tc = "skipToNext"; break;
      case "previous": key = 88; tc = "skipToPrevious"; break;
      default: return err("bad cmd: " + cmd);
    }
    Target t = resolveTarget();
    String pkg = t.pkg;

    // 1. Direct MediaSession transport controls when target has an active session
    if (t.sess != null) {
      String m = tc;
      if (m == null) m = t.sess.playing() ? "pause" : "play";
      if (transport(t.sess, m)) {
        logMethod = "session";
        return "{\"ok\":true,\"method\":\"session\",\"package\":" + js(pkg) + "}";
      }
      // session exists but transport failed: media button to that controller
      if (t.sess.ctl != null) {
        try {
          long now = android.os.SystemClock.uptimeMillis();
          Object down = android.view.KeyEvent.class.getConstructor(long.class, long.class, int.class, int.class, int.class).newInstance(now, now, 0, key, 0);
          Object up = android.view.KeyEvent.class.getConstructor(long.class, long.class, int.class, int.class, int.class).newInstance(now, now, 1, key, 0);
          call(t.sess.ctl, "dispatchMediaButtonEvent", down); call(t.sess.ctl, "dispatchMediaButtonEvent", up);
          logMethod = "session-key";
          return "{\"ok\":true,\"method\":\"session-key\",\"package\":" + js(pkg) + "}";
        } catch (Throwable ignore) {}
      }
    }

    // 2. Sessionless foreground player (e.g. UPlayer): NEVER call cmd media_session dispatch
    //    because that could hit a stale background app! Target it directly via audio state + key injection.
    if (t.sessionlessFg) {
      if (cmd.equals("play") || cmd.equals("pause") || cmd.equals("stop") || cmd.equals("play-pause"))
        return sessionlessToggle(cmd, pkg);
      if (!injectKey(key)) { logMethod = "keys-err"; return err("media " + cmd + " failed"); }
      logMethod = "keys";
      return "{\"ok\":true,\"method\":\"inject\",\"approx\":true,\"package\":" + js(pkg) + "}";
    }

    // 3. Fallback when no session API match and no sessionless foreground player
    boolean noButtons = mediaButtonSessionNull();
    if (!noButtons && dispatch(cmd)) {
      logMethod = "dispatch";
      return "{\"ok\":true,\"method\":\"dispatch\",\"package\":" + js(pkg) + "}";
    }
    if (noButtons && (cmd.equals("play") || cmd.equals("pause") || cmd.equals("stop") || cmd.equals("play-pause")))
      return sessionlessToggle(cmd, pkg);
    if (noButtons) {
      if (!injectKey(key)) { logMethod = "keys-err"; return err("media " + cmd + " failed"); }
      logMethod = "keys";
      return "{\"ok\":true,\"method\":\"inject\",\"approx\":true,\"package\":" + js(pkg) + "}";
    }
    if (keyevents(key, 1)) {
      logMethod = "keys";
      return "{\"ok\":true,\"method\":\"keys\",\"approx\":true,\"package\":" + js(pkg) + "}";
    }
    logMethod = "keys-err";
    return err("media " + cmd + " failed");
  }

  static long seekStep(Map<String, String> p) throws Exception {
    long st = lng(p, "step_ms", -1);
    if (st <= 0) {
      st = 10000;
      try {
        File f = new File("/data/local/voicebot/seek_step_ms");
        if (f.isFile()) { try (BufferedReader r = new BufferedReader(new FileReader(f))) { String l = r.readLine(); if (l != null) st = Long.parseLong(l.trim()); } }
      } catch (Throwable ignore) {}
    }
    if (st < 1000) st = 1000;
    lastSeekStepMs = st;
    return st;
  }

  static String seekResp(long pos, long dur, String method, String pkg) {
    return "{\"ok\":true,\"position_ms\":" + pos + ",\"duration_ms\":" + dur + ",\"method\":" + js(method) + ",\"package\":" + js(pkg) + "}";
  }

  static String ctlSeek(Map<String, String> p) throws Exception {
    boolean hasDelta = p.containsKey("delta_ms") && !p.get("delta_ms").trim().isEmpty();
    boolean hasTo = p.containsKey("to_ms") && !p.get("to_ms").trim().isEmpty();
    if (!hasDelta && !hasTo) return err("seek needs delta_ms or to_ms");
    long delta = hasDelta ? lng(p, "delta_ms", 0) : 0;
    long to = hasTo ? lng(p, "to_ms", 0) : -1;
    p_stepOverride = p.containsKey("step_ms") && !p.get("step_ms").trim().isEmpty();
    long step = seekStep(p);

    Target t = resolveTarget();
    if (t.sess != null) {
      Sess s = t.sess;
      long cur = s.position();
      boolean zona = ZONA_PKG.equals(s.pkg);
      if (cur < 0 && zona) cur = zonaSavedPosition();
      long target = hasTo ? to : (cur >= 0 ? cur + delta : -1);
      boolean canSeek = s.actions == 0 || (s.actions & 256L) != 0; // ACTION_SEEK_TO
      // Zona: its session reports no state/actions; only trust seekTo when it explicitly advertises ACTION_SEEK_TO.
      if (zona && (s.actions & 256L) == 0) canSeek = false;
      if (target >= 0 && canSeek) {
        if (s.duration > 0 && target > s.duration) target = s.duration;
        if (target < 0) target = 0;
        if (transport(s, "seekTo", target)) {
          logMethod = "session";
          return seekResp(target, s.duration, "session", s.pkg);
        }
      }
      if (hasTo && cur < 0) return err("position unknown");
      long d = hasTo ? to - cur : delta;
      return seekByKeys(d, step, cur, s.duration, s.pkg);
    }

    // Sessionless foreground player or dumpsys fallback
    long cur = t.dump != null ? dumpPosition(t.dump) : -1;
    String pkg = t.pkg;
    if (hasTo) {
      if (cur < 0) return err("no session and position unknown");
      delta = to - cur;
    }
    return seekByKeys(delta, step, cur, -1, pkg);
  }

  static String seekByKeys(long delta, long step, long cur, long dur, String pkg) {
    SeekProfile prof = profileFor(pkg);
    if (prof != SEEK_DEFAULT && !p_stepOverride) step = prof.stepMs;
    int n = (int) Math.round(Math.abs(delta) / (double) step);
    if (n == 0 && delta != 0) n = 1;

    final long budgetMs = 13000L; // stay safely under the 18s client timeout
    long startMs = android.os.SystemClock.uptimeMillis();
    int presses = 0;
    boolean capped = false;
    if (n > 0) {
      int code = delta > 0 ? 22 : 21; // DPAD_RIGHT / DPAD_LEFT
      int total = n + (prof.showFirst ? 1 : 0);
      for (int i = 0; i < total; i++) {
        if (i > 0) {
          if (android.os.SystemClock.uptimeMillis() - startMs >= budgetMs) {
            capped = true;
            break;
          }
          sleepMs(prof.gapMs);
        }
        if (!injectKey(code)) { logMethod = "keys-err"; return err("seek key injection failed"); }
        presses++;
      }
      if (prof.commitCenter && presses > 0) {
        sleepMs(prof.commitDelayMs);
        if (!injectKey(23)) { logMethod = "keys-err"; return err("seek commit (DPAD_CENTER) failed"); }
      }
    }
    logMethod = "keys";
    int stepsDone = Math.max(0, presses - (prof.showFirst ? 1 : 0));
    long actualDelta = (long) stepsDone * step * (delta > 0 ? 1 : -1);
    boolean known = cur >= 0;
    long pos = known ? Math.max(0, cur + actualDelta) : -1;
    if (dur > 0 && pos > dur) pos = dur;
    boolean approx = !known || capped;
    return "{\"ok\":true"
        + (approx ? ",\"approx\":true" : "")
        + (capped ? ",\"capped\":true,\"actual_delta_ms\":" + actualDelta + ",\"requested_delta_ms\":" + delta : "")
        + ",\"position_ms\":" + pos
        + ",\"duration_ms\":" + dur
        + ",\"method\":\"keys\",\"presses\":" + presses
        + ",\"step_ms\":" + step
        + ",\"commit\":" + prof.commitCenter
        + ",\"package\":" + js(pkg) + "}";
  }

  static String statusResp(String pkg, String state, long pos, long dur, String title, String src) {
    return statusResp(pkg, state, pos, dur, title, src, null, null);
  }

  static String statusResp(String pkg, String state, long pos, long dur, String title, String src, String videoId, String artist) {
    logMethod = src;
    return "{\"ok\":true,\"package\":" + js(pkg) + ",\"state\":" + js(state) + ",\"position_ms\":" + pos + ",\"duration_ms\":" + dur + ",\"title\":" + js(title) + ",\"source\":" + js(src)
        + (videoId != null ? ",\"video_id\":" + js(videoId) : "") + (artist != null ? ",\"artist\":" + js(artist) : "") + "}";
  }

  // ---- SmartTube: its MediaSession metadata title is the bogus string "OK", so read the real video from
  // SmartTube's own watch-history state file (files/app_prefs/<profile>_state_updater_data). The most recently
  // watched entry is stored last; it is accepted only if its duration matches the session duration.
  static final String SMARTTUBE_PREFS = "/data/data/org.smarttube.stable/files/app_prefs";

  static boolean isSmartTube(String pkg) {
    if (pkg == null) return false;
    String p = pkg.toLowerCase();
    return p.contains("smarttube") || p.contains("liskovsoft");
  }

  static String readFileUtf8(File f) throws Exception {
    byte[] buf = new byte[(int) f.length()];
    try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
      int off = 0;
      while (off < buf.length) { int n = in.read(buf, off, buf.length - off); if (n < 0) break; off += n; }
      return new String(buf, 0, off, "UTF-8");
    }
  }

  static boolean ytId(String s) { return s != null && s.matches("[A-Za-z0-9_-]{11}") && !s.equals("null"); }

  /** Returns {videoId, title, channel} of the SmartTube history entry matching the session duration, or null.
   *  Records are separated by "&si;<speed>"; the newest record is last and may lack a trailing "&si;". */
  static String[] smartTubeLastEntry(long sessionDur, long[] outDur) {
    try {
      File dir = new File(SMARTTUBE_PREFS);
      File[] fs = dir.listFiles();
      if (fs == null) return null;
      File best = null;
      for (File f : fs) {
        if (!f.getName().endsWith("_state_updater_data") || f.length() == 0) continue;
        if (best == null || f.lastModified() > best.lastModified()) best = f;
      }
      if (best == null) return null;
      String data = readFileUtf8(best);
      java.util.List<String> chunks = new ArrayList<>();
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("&si;[0-9.]+").matcher(data);
      int prev = 0;
      while (m.find()) { chunks.add(data.substring(prev, m.start())); prev = m.end(); }
      if (prev < data.length()) chunks.add(data.substring(prev));
      String[] fallback = null;
      long fbDur = -1;
      for (int k = chunks.size() - 1; k >= 0; k--) {
        String ch = chunks.get(k);
        String[] f = ch.split("&vi;", -1);
        for (int i = 0; i + 2 < f.length; i++) {
          if (!ytId(f[i]) || !"null".equals(f[i + 1]) || !"null".equals(f[i + 2])) continue;
          String title = (i >= 1 && !"null".equals(f[i - 1]) && f[i - 1].length() > 0) ? f[i - 1] : null;
          String chan = null;
          for (int j = i + 3; j + 1 < f.length; j++) {
            if (f[j].matches("-?\\d+(\\.\\d+)?([eE]-?\\d+)?")) {
              if ((title == null || "OK".equals(title)) && !"null".equals(f[j + 1]) && f[j + 1].length() > 0) title = f[j + 1];
              if (j + 2 < f.length && !"null".equals(f[j + 2])) chan = f[j + 2].split(" \u2022 ")[0].trim();
              break;
            }
          }
          long dur = -1;
          java.util.regex.Matcher dm = java.util.regex.Pattern.compile("&sf;([^&]*)&sf;([^&]*)&sf;").matcher(ch);
          while (dm.find()) { try { dur = Long.parseLong(dm.group(2).trim()); } catch (Exception ignore) {} }
          if (fallback == null) { fallback = new String[] { f[i], title, chan }; fbDur = dur; }
          if (sessionDur > 0 && dur > 0 && Math.abs(sessionDur - dur) <= 2000) {
            if (outDur != null) outDur[0] = dur;
            return new String[] { f[i], title, chan };
          }
          break; // one video per record
        }
      }
      // No duration match: accept the newest entry only when the session gives no duration.
      if (sessionDur <= 0 && fallback != null) { if (outDur != null) outDur[0] = fbDur; return fallback; }
    } catch (Throwable t) {
      System.out.println("smarttube history read failed: " + t);
    }
    return null;
  }

  /** Enrich a SmartTube status: returns {videoId, title, channel} or null when no reliable entry. */
  static String[] smartTubeNow(String pkg, long sessionDur) {
    if (!isSmartTube(pkg)) return null;
    long[] d = new long[] { -1 };
    return smartTubeLastEntry(sessionDur, d);
  }

  // ---- GET /history/resolve?title=<title> (voiceBot 1.2.9, read-only): maps a SmartTube video title to its
  // YouTube video id using SmartTube's own watch-history state files (all profiles). Without a title the most
  // recent history entry is returned.
  static class HistEntry {
    String id, file; long pos = -1, dur = -1, fileMtime; int idx;
    List<String> titles = new ArrayList<>();
  }

  static List<HistEntry> smartTubeHistory() {
    List<HistEntry> out = new ArrayList<>();
    File[] fs = new File(SMARTTUBE_PREFS).listFiles();
    if (fs == null) return out;
    List<File> files = new ArrayList<>();
    for (File f : fs) if (f.getName().endsWith("_state_updater_data") && f.length() > 0) files.add(f);
    // insertion sort by mtime (oldest file first); no anonymous class (d8 fails on one here)
    for (int a = 1; a < files.size(); a++) {
      File x = files.get(a); int b = a - 1;
      while (b >= 0 && files.get(b).lastModified() > x.lastModified()) { files.set(b + 1, files.get(b)); b--; }
      files.set(b + 1, x);
    }
    for (File f : files) {
      String data;
      try { data = readFileUtf8(f); } catch (Throwable t) { continue; }
      List<String> chunks = new ArrayList<>();
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("&si;[0-9.]+").matcher(data);
      int prev = 0;
      while (m.find()) { chunks.add(data.substring(prev, m.start())); prev = m.end(); }
      if (prev < data.length()) chunks.add(data.substring(prev));
      for (int k = 0; k < chunks.size(); k++) {
        String ch = chunks.get(k);
        String[] f2 = ch.split("&vi;", -1);
        for (int i = 0; i + 2 < f2.length; i++) {
          // video id sits at index 3; the field after the next one may hold a playlist id (RD...) instead of null
          if (i != 3 || !ytId(f2[i]) || !"null".equals(f2[i + 1])) continue;
          HistEntry e = new HistEntry();
          e.id = f2[i]; e.file = f.getName(); e.fileMtime = f.lastModified(); e.idx = k;
          if (i >= 1) addTitle(e, f2[i - 1]);
          if (f2.length > 17) addTitle(e, f2[17]); // display title (may be "OK" while playing)
          java.util.regex.Matcher dm = java.util.regex.Pattern.compile("&sf;([^&]*)&sf;([^&]*)&sf;").matcher(ch);
          while (dm.find()) {
            try { e.pos = Long.parseLong(dm.group(1).trim()); } catch (Exception ignore) {}
            try { e.dur = Long.parseLong(dm.group(2).trim()); } catch (Exception ignore) {}
          }
          out.add(e);
          break; // one video per record
        }
      }
    }
    return out;
  }

  static void addTitle(HistEntry e, String t) {
    if (t == null) return;
    t = t.trim();
    if (t.isEmpty() || "null".equals(t) || "OK".equals(t)) return;
    if (!e.titles.contains(t)) e.titles.add(t);
  }

  static String normTitle(String s) {
    if (s == null) return "";
    StringBuilder sb = new StringBuilder();
    boolean sp = true;
    for (char c : s.toLowerCase(Locale.ROOT).toCharArray()) {
      if (c == '\u0451') c = '\u0435';
      if (Character.isLetterOrDigit(c)) { sb.append(c); sp = false; }
      else if (!sp) { sb.append(' '); sp = true; }
    }
    return sb.toString().trim();
  }

  /** Match quality 0..100 between normalized query and normalized title. */
  static int titleScore(String q, String t) {
    if (q.isEmpty() || t.isEmpty()) return 0;
    if (q.equals(t)) return 100;
    if (t.startsWith(q)) return 95;
    if (t.contains(q)) return 90;
    if (q.startsWith(t) && t.length() >= 6) return 85;          // stored title truncated
    if (q.contains(t) && t.length() >= 8) return 80;
    String[] qw = q.split(" "), tw = t.split(" ");
    int sig = 0, hit = 0;
    for (String w : qw) {
      if (w.length() < 2) continue;
      sig++;
      boolean found = false;
      for (String x : tw) {
        if (x.equals(w) || (w.length() >= 4 && x.startsWith(w)) || (x.length() >= 4 && w.startsWith(x))) { found = true; break; }
      }
      if (found) hit++;
    }
    if (sig == 0 || hit == 0) return 0;
    double r = (double) hit / sig;
    if (sig == 1) return qw[0].length() >= 5 && r == 1 ? 60 : 0;
    return r >= 0.6 ? (int) (40 + 30 * r) : 0;
  }

  static String historyResolve(String title) {
    List<HistEntry> all = smartTubeHistory();
    if (all.isEmpty()) return "{\"ok\":false}";
    HistEntry best = null; String bestTitle = null;
    String q = normTitle(title);
    if (q.isEmpty()) {
      // newest file (by mtime) first in reverse; its last record is the most recent one
      long newest = -1;
      for (HistEntry e : all) newest = Math.max(newest, e.fileMtime);
      for (HistEntry e : all) if (e.fileMtime == newest) best = e;
      if (best != null && !best.titles.isEmpty()) bestTitle = best.titles.get(best.titles.size() - 1);
    } else {
      int bestScore = 0;
      for (HistEntry e : all) { // ascending recency: on equal score the later (more recent) entry wins
        for (String t : e.titles) {
          int sc = titleScore(q, normTitle(t));
          if (sc > 0 && sc >= bestScore) { bestScore = sc; best = e; bestTitle = t; }
        }
      }
    }
    if (best == null) return "{\"ok\":false}";
    if (bestTitle == null) { // e.g. latest record stored "OK": take a title of the same video from any record
      for (HistEntry e : all) if (e.id.equals(best.id) && !e.titles.isEmpty()) bestTitle = e.titles.get(0);
    }
    return "{\"ok\":true,\"video_id\":" + js(best.id) + ",\"title\":" + js(bestTitle)
        + ",\"position_ms\":" + best.pos + ",\"duration_ms\":" + best.dur + "}";
  }

  /** Title stored for an exact video id in any SmartTube profile/record (never "OK"), or null. */
  static String smartTubeTitleForId(String id) {
    if (!ytId(id)) return null;
    String best = null;
    for (HistEntry e : smartTubeHistory()) {
      if (id.equals(e.id) && !e.titles.isEmpty()) best = e.titles.get(0);
    }
    return best;
  }

  static boolean badTitle(String t) {
    return t == null || t.trim().isEmpty() || "OK".equals(t.trim()) || "null".equals(t.trim());
  }

  /** GET /history/resolve?video_id=<id>: the exact video's title/position from SmartTube history. */
  static String historyResolveId(String id) {
    List<HistEntry> all = smartTubeHistory();
    HistEntry best = null; String title = null;
    for (HistEntry e : all) {
      if (!id.equals(e.id)) continue;
      best = e;
      if (!e.titles.isEmpty()) title = e.titles.get(0);
    }
    if (best == null) return "{\"ok\":false}";
    long pos = best.pos, dur = best.dur;
    if (pos < 0 || dur < 0) for (HistEntry e : all) if (id.equals(e.id)) { if (pos < 0) pos = e.pos; if (dur < 0) dur = e.dur; }
    return "{\"ok\":true,\"video_id\":" + js(id) + ",\"title\":" + js(title)
        + ",\"position_ms\":" + pos + ",\"duration_ms\":" + dur + "}";
  }

  static String stateName(int st) {
    if (st == 3 || st == 4 || st == 5 || st == 6) return "playing";
    if (st == 2) return "paused";
    return st < 0 ? "none" : "paused";
  }

  // ---- Zona (mobi.zona): its ZonaPlayer MediaSession carries no title and reports state NONE, so while the
  // Zona player is on screen (Zona visible, or visible under the voiceBot overlay) and Zona has an audio player,
  // read the last played entity from shared_prefs/history.xml (entity_id_history, newest first) and its title
  // from databases/zonadb movie_cache. Never used when Zona is not the visible player (e.g. on the launcher).
  static final String ZONA_PKG = "mobi.zona";

  static String zonaHistoryFirstId(String xml) {
    if (xml == null) return null;
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(
        "<string name=\"entity_id_history\">\\s*\\[\\s*(?:&quot;|\")([^\"&]+)(?:&quot;|\")").matcher(xml);
    return m.find() ? m.group(1).trim() : null;
  }

  static long zonaPosition(String xml, String id) {
    if (xml == null || id == null) return -1;
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(
        "<long name=\"" + java.util.regex.Pattern.quote(id) + "(?:S\\d+E\\d+)?\" value=\"(\\d+)\"").matcher(xml);
    long best = -1;
    while (m.find()) { try { best = Math.max(best, Long.parseLong(m.group(1))); } catch (Exception ignore) {} }
    return best;
  }

  /** {title, year, type} from a Zona movie_cache json, or null. */
  static String[] zonaTitleFromJson(String json) {
    if (json == null) return null;
    try {
      org.json.JSONObject o = new org.json.JSONObject(json);
      org.json.JSONObject n = o.optJSONObject("name");
      String title = null;
      if (n != null) {
        title = n.optString("ru", "");
        if (title == null || title.trim().isEmpty()) title = n.optString("original", "");
        if (title == null || title.trim().isEmpty()) title = n.optString("en", "");
      }
      if (title == null || title.trim().isEmpty()) return null;
      String year = o.has("year") && !o.isNull("year") ? String.valueOf(o.opt("year")) : "";
      if (!year.matches("(19|20)\\d{2}")) year = "";
      return new String[] { title.trim(), year, o.optString("_type", "") };
    } catch (Throwable t) { return null; }
  }

  /** Position saved by Zona for the most recent history item, or -1. Reads files only. */
  static long zonaSavedPosition() {
    try {
      File h = new File("/data/data/mobi.zona/shared_prefs/history.xml");
      if (!h.isFile()) return -1;
      String id = zonaHistoryFirstId(readFileUtf8(h));
      if (id == null || !id.matches("\\d+")) return -1;
      File pp = new File("/data/data/mobi.zona/shared_prefs/playback_position.xml");
      return pp.isFile() ? zonaPosition(readFileUtf8(pp), id) : -1;
    } catch (Throwable t) { return -1; }
  }

  static String[] zonaNow() {
    try {
      File h = new File("/data/data/mobi.zona/shared_prefs/history.xml");
      if (!h.isFile()) return null;
      String id = zonaHistoryFirstId(readFileUtf8(h));
      if (id == null || !id.matches("\\d+")) return null;
      String json = null;
      // Android SQLiteDatabase.openDatabase fails inside root app_process ("Unable to find app for caller"),
      // so query through the sqlite3 CLI, read-only. id is validated as digits above.
      Sh q = sh(3000, "/system/bin/sqlite3", "-readonly", "/data/data/mobi.zona/databases/zonadb",
          "SELECT json FROM movie_cache WHERE id='" + id + "';");
      if (q.code == 0 && q.out != null && q.out.trim().startsWith("{")) json = q.out.trim();
      else System.out.println("[" + nowStamp() + "] zona sqlite3 query failed code=" + q.code + " out=" + (q.out == null ? "" : q.out.trim()));
      String[] t = zonaTitleFromJson(json);
      if (t == null) return null;
      long pos = -1;
      File pp = new File("/data/data/mobi.zona/shared_prefs/playback_position.xml");
      if (pp.isFile()) pos = zonaPosition(readFileUtf8(pp), id);
      String title = t[0] + (t[1].isEmpty() ? "" : " (" + t[1] + ")") + ("Serial".equals(t[2]) ? " (сериал)" : "");
      return new String[] { title, String.valueOf(pos), id };
    } catch (Throwable e) {
      System.out.println("[" + nowStamp() + "] zona history read failed: " + e);
      return null;
    }
  }

  static String ctlStatus() {
    Target t = resolveTarget();
    if (t.sess != null) {
      Sess s = t.sess;
      String st = s.state < 0 ? "none" : (s.playing() ? "playing" : (s.state == 2 ? "paused" : "paused"));
      if (s.state == 0 || s.state == 1 || s.state == 7) st = "none";
      if (ZONA_PKG.equals(s.pkg) && (s.title == null || s.title.trim().isEmpty())
          && t.pkg != null && ZONA_PKG.equals(t.pkg) && ZONA_PKG.equals(resolveTargetFgPlayer())) {
        String au = audioState(ZONA_PKG);
        if (st.equals("none") && "started".equals(au)) st = "playing";
        if (st.equals("none") && "paused".equals(au)) st = "paused";
        if (!st.equals("none")) {
          String[] z = zonaNow();
          if (z != null) {
            long pos = s.position() >= 0 ? s.position() : Long.parseLong(z[1]);
            return statusResp(s.pkg, st, pos, s.duration, z[0], "session+zona");
          }
        }
      }
      String[] stv = smartTubeNow(s.pkg, s.duration);
      if (stv != null) {
        String stitle = stv[1] != null && stv[1].length() > 0 ? stv[1] : s.title;
        if (badTitle(stitle) && ytId(stv[0])) {
          String real = smartTubeTitleForId(stv[0]);
          if (real != null) stitle = real;
        }
        return statusResp(s.pkg, st, s.position(), s.duration, stitle, "session+smarttube", stv[0], stv[2]);
      }
      return statusResp(s.pkg, st, s.position(), s.duration, s.title, "session");
    }
    if (t.sessionlessFg && t.pkg != null) {
      String au = audioState(t.pkg);
      if (ZONA_PKG.equals(t.pkg) && ("started".equals(au) || "paused".equals(au))) {
        String[] z = zonaNow();
        if (z != null) return statusResp(t.pkg, "started".equals(au) ? "playing" : "paused", Long.parseLong(z[1]), -1, z[0], "audio+zona");
      }
      if ("started".equals(au)) return statusResp(t.pkg, "playing", -1, -1, null, "audio");
      if ("paused".equals(au)) return statusResp(t.pkg, "paused", -1, -1, null, "audio");
      return statusResp(t.pkg, "none", -1, -1, null, "audio");
    }
    Dump d = t.dump;
    if (d == null) return statusResp(null, "none", -1, -1, null, "none");
    String st = d.state == 3 ? "playing" : (d.state == 2 ? "paused" : (d.state < 0 ? "none" : "paused"));
    if (d.state == 0 || d.state == 1 || d.state == 7) st = "none";
    if (st.equals("none") && d.pkg != null && !isSystemSession(d.pkg)) {
      String au = audioState(d.pkg);
      if ("started".equals(au)) return statusResp(d.pkg, "playing", dumpPosition(d), d.duration, d.title, "audio");
      if ("paused".equals(au)) return statusResp(d.pkg, "paused", dumpPosition(d), d.duration, d.title, "audio");
    }
    return statusResp(d.pkg, st, dumpPosition(d), d.duration, d.title, "dumpsys");
  }

  static Boolean streamMuted() {
    Object ctx = context(); if (ctx == null) return null;
    try {
      Object amgr = call(ctx, "getSystemService", "audio");
      return (Boolean) call(amgr, "isStreamMute", 3);
    } catch (Throwable e) { return null; }
  }

  static String ctlVolume(Map<String, String> p) throws Exception {
    String dir = p.getOrDefault("dir", "").trim();
    int steps = (int) lng(p, "steps", 1);
    if (steps < 1) steps = 1; if (steps > 30) steps = 30;
    int key;
    switch (dir) {
      case "up": key = 24; break;
      case "down": key = 25; break;
      case "mute": case "unmute": key = 164; steps = 1; break;
      default: return err("bad dir: " + dir);
    }
    Boolean muted = (key == 164) ? streamMuted() : null;
    if (muted != null && ((dir.equals("mute") && muted) || (dir.equals("unmute") && !muted))) {
      logMethod = "noop";
      return "{\"ok\":true,\"method\":\"noop\",\"muted\":" + muted + "}";
    }
    if (!keyevents(key, steps)) {
      Object ctx = context();
      if (ctx == null) return err("volume keyevent failed");
      try {
        Object amgr = call(ctx, "getSystemService", "audio");
        int adj = dir.equals("up") ? 1 : dir.equals("down") ? -1 : dir.equals("mute") ? -100 : 100;
        for (int i = 0; i < steps; i++) call(amgr, "adjustStreamVolume", 3, adj, 0);
        logMethod = "audiomanager";
        return "{\"ok\":true,\"method\":\"audiomanager\"}";
      } catch (Throwable e) { return err("volume failed: " + e); }
    }
    logMethod = "keys";
    if (key == 164 && muted == null) return "{\"ok\":true,\"method\":\"keys-toggle\"}";
    return "{\"ok\":true,\"method\":\"keys\"}";
  }

  static String ctlKey(Map<String, String> p) throws Exception {
    long code = lng(p, "code", -1);
    if (code < 0 || code > 1000) return err("bad code");
    int rep = (int) lng(p, "repeat", 1);
    if (rep < 1) rep = 1; if (rep > 50) rep = 50;
    if (!keyevents((int) code, rep)) return err("keyevent failed");
    logMethod = "keys";
    return "{\"ok\":true,\"code\":" + code + ",\"repeat\":" + rep + "}";
  }

  static String js(String s) {
    if (s == null) return "null";
    StringBuilder sb = new StringBuilder("\"");
    for (char c : s.toCharArray()) {
      switch (c) { case '"': sb.append("\\\""); break; case '\\': sb.append("\\\\"); break; case '\n': sb.append("\\n"); break; case '\r': sb.append("\\r"); break; case '\t': sb.append("\\t"); break;
        default: if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
    }
    return sb.append('"').toString();
  }

  // ---- GET /history/apps and GET /zona/resolve (VOI-26, read-only): unified watch history across
  // the active SmartTube account and all installed cinema apps on the TV box.

  static String xmlUnescape(String s) {
    if (s == null) return "";
    return s.replace("&quot;", "\"").replace("&apos;", "'").replace("&lt;", "<")
        .replace("&gt;", ">").replace("&amp;", "&");
  }

  /** Active SmartTube account display name from files/global_prefs/media_service_account_data, or null. */
  static String smartTubeActiveAccount() {
    try {
      File f = new File("/data/data/org.smarttube.stable/files/global_prefs/media_service_account_data");
      if (!f.isFile()) return null;
      String raw = readFileUtf8(f);
      if (raw == null || raw.isEmpty()) return null;
      String[] recs = raw.split("%AR%", -1);
      for (String rec : recs) {
        String[] parts = rec.split("%OB%", -1);
        if (parts.length >= 4 && "true".equals(parts[3].trim())) {
          String name = parts[1].trim();
          if (!name.isEmpty() && !"null".equals(name)) return name;
        }
      }
    } catch (Throwable ignore) {}
    return null;
  }

  static File smartTubeActiveStateFile(String[] outAccount) {
    File dir = new File(SMARTTUBE_PREFS);
    String acct = smartTubeActiveAccount();
    if (acct != null) {
      outAccount[0] = acct;
      File exact = new File(dir, acct.replace(' ', '_') + "_state_updater_data");
      if (exact.isFile() && exact.length() > 0) return exact;
    }
    File[] fs = dir.listFiles();
    if (fs == null) return null;
    File best = null;
    for (File f : fs) {
      if (!f.getName().endsWith("_state_updater_data") || f.length() == 0) continue;
      if (best == null || f.lastModified() > best.lastModified()) best = f;
    }
    if (best != null && outAccount[0] == null) {
      String n = best.getName();
      outAccount[0] = n.substring(0, n.length() - "_state_updater_data".length()).replace('_', ' ');
    }
    return best;
  }

  static class StItem {
    String id, title; long pos = -1, dur = -1; double pct = -1;
  }

  static List<StItem> smartTubeActiveHistory(int limit, String[] outAccount) {
    List<StItem> out = new ArrayList<>();
    File f = smartTubeActiveStateFile(outAccount);
    if (f == null || !f.isFile()) return out;
    String data;
    try { data = readFileUtf8(f); } catch (Throwable t) { return out; }
    List<String> chunks = new ArrayList<>();
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("&si;[0-9.]+").matcher(data);
    int prev = 0;
    while (m.find()) { chunks.add(data.substring(prev, m.start())); prev = m.end(); }
    if (prev < data.length()) chunks.add(data.substring(prev));

    // Walk chunks oldest->newest, keeping latest occurrence per video_id (preserve recency order).
    LinkedHashMap<String, StItem> byId = new LinkedHashMap<>();
    for (int k = 0; k < chunks.size(); k++) {
      String ch = chunks.get(k);
      String[] f2 = ch.split("&vi;", -1);
      if (f2.length <= 4 || !ytId(f2[3]) || !"null".equals(f2[4])) continue;
      String id = f2[3];
      StItem prevItem = byId.remove(id);
      StItem it = new StItem();
      it.id = id;
      String t1 = f2.length > 2 ? f2[2].trim() : "";
      String t2 = f2.length > 17 ? f2[17].trim() : "";
      if (!badTitle(t2)) it.title = t2;
      else if (!badTitle(t1)) it.title = t1;
      else if (prevItem != null) it.title = prevItem.title;
      if (f2.length > 16) {
        try { it.pct = Double.parseDouble(f2[16].trim()); } catch (Exception ignore) {}
      }
      java.util.regex.Matcher dm = java.util.regex.Pattern.compile("&sf;([^&]*)&sf;([^&]*)&sf;").matcher(ch);
      while (dm.find()) {
        try { it.pos = Long.parseLong(dm.group(1).trim()); } catch (Exception ignore) {}
        try { it.dur = Long.parseLong(dm.group(2).trim()); } catch (Exception ignore) {}
      }
      if (it.pos < 0 && prevItem != null) it.pos = prevItem.pos;
      if (it.dur < 0 && prevItem != null) it.dur = prevItem.dur;
      if (it.pct < 0 && it.pos >= 0 && it.dur > 0) it.pct = (100.0 * it.pos) / it.dur;
      byId.put(id, it);
    }
    List<StItem> all = new ArrayList<>(byId.values());
    for (int i = all.size() - 1; i >= 0 && out.size() < limit; i--) {
      StItem it = all.get(i);
      if (badTitle(it.title)) continue;
      out.add(it);
    }
    return out;
  }

  static List<String> zonaHistoryIds(String xml) {
    List<String> ids = new ArrayList<>();
    if (xml == null) return ids;
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(
        "<string name=\"entity_id_history\">([^<]*)</string>").matcher(xml);
    if (!m.find()) return ids;
    String arr = xmlUnescape(m.group(1));
    java.util.regex.Matcher im = java.util.regex.Pattern.compile("\"(\\d+)\"").matcher(arr);
    while (im.find()) {
      String id = im.group(1);
      if (!ids.contains(id)) ids.add(id);
    }
    return ids;
  }

  static class ZonaItem {
    String id, title, year, type; long pos = -1;
  }

  static List<ZonaItem> zonaHistoryList(int limit) {
    List<ZonaItem> out = new ArrayList<>();
    try {
      File h = new File("/data/data/mobi.zona/shared_prefs/history.xml");
      if (!h.isFile()) return out;
      List<String> ids = zonaHistoryIds(readFileUtf8(h));
      if (ids.isEmpty()) return out;
      if (ids.size() > limit) ids = ids.subList(0, limit);
      StringBuilder inClause = new StringBuilder();
      for (int i = 0; i < ids.size(); i++) {
        if (i > 0) inClause.append(',');
        inClause.append('\'').append(ids.get(i)).append('\'');
      }
      Map<String, String[]> meta = new HashMap<>();
      Sh q = sh(4000, "/system/bin/sqlite3", "-readonly", "-separator", "\t",
          "/data/data/mobi.zona/databases/zonadb",
          "SELECT id, json FROM movie_cache WHERE id IN (" + inClause + ");");
      if (q.code == 0 && q.out != null) {
        for (String line : q.out.split("\n")) {
          int tab = line.indexOf('\t');
          if (tab <= 0) continue;
          String id = line.substring(0, tab).trim();
          String[] t = zonaTitleFromJson(line.substring(tab + 1).trim());
          if (t != null) meta.put(id, t);
        }
      }
      String ppXml = null;
      File pp = new File("/data/data/mobi.zona/shared_prefs/playback_position.xml");
      if (pp.isFile()) { try { ppXml = readFileUtf8(pp); } catch (Throwable ignore) {} }
      for (String id : ids) {
        String[] t = meta.get(id);
        if (t == null) continue;
        ZonaItem zi = new ZonaItem();
        zi.id = id;
        zi.title = t[0] + (t[1].isEmpty() ? "" : " (" + t[1] + ")") + ("Serial".equals(t[2]) ? " (сериал)" : "");
        zi.year = t[1];
        zi.type = t[2];
        zi.pos = ppXml != null ? zonaPosition(ppXml, id) : -1;
        out.add(zi);
      }
    } catch (Throwable ignore) {}
    return out;
  }

  static String zonaResolve(String title) {
    List<ZonaItem> list = zonaHistoryList(25);
    if (list.isEmpty()) return "{\"ok\":false}";
    String q = normTitle(title);
    ZonaItem best = null;
    if (q.isEmpty()) {
      best = list.get(0);
    } else {
      int bestScore = 0;
      for (ZonaItem zi : list) {
        int sc = titleScore(q, normTitle(zi.title));
        if (sc > bestScore) { bestScore = sc; best = zi; }
      }
    }
    if (best == null) return "{\"ok\":false}";
    return "{\"ok\":true,\"id\":" + js(best.id) + ",\"title\":" + js(best.title)
        + ",\"year\":" + js(best.year == null || best.year.isEmpty() ? null : best.year)
        + ",\"url\":" + js("https://mobi.zona/movie/" + best.id)
        + ",\"position_ms\":" + best.pos + "}";
  }

  static String cleanVideoFilename(String name, String[] outYear) {
    if (name == null) return "";
    String s = name.replaceAll("\\.(mkv|mp4|avi|ts|m2ts|mov|webm)$", "");
    s = s.replace('.', ' ').replace('_', ' ').trim();
    java.util.regex.Matcher ym = java.util.regex.Pattern.compile("\\b((?:19|20)\\d{2})\\b").matcher(s);
    if (ym.find()) {
      outYear[0] = ym.group(1);
      s = s.substring(0, ym.start()).trim();
    }
    s = s.replaceAll("\\s+", " ").trim();
    return s.isEmpty() ? name : s;
  }

  static void appendFilmJson(StringBuilder sb, boolean[] first, String title, String year, String app,
      String pkg, long posMs, long durMs, long lastSeenMs, String openUrl, String extra) {
    if (!first[0]) sb.append(',');
    first[0] = false;
    sb.append("{\"kind\":\"film\",\"app\":").append(js(app))
      .append(",\"package\":").append(js(pkg))
      .append(",\"title\":").append(js(title));
    if (year != null && !year.isEmpty()) sb.append(",\"year\":").append(js(year));
    if (posMs >= 0) sb.append(",\"position_ms\":").append(posMs);
    if (durMs > 0) sb.append(",\"duration_ms\":").append(durMs);
    if (lastSeenMs > 0) sb.append(",\"last_seen_ms\":").append(lastSeenMs);
    if (openUrl != null && !openUrl.isEmpty()) sb.append(",\"open_url\":").append(js(openUrl));
    if (extra != null && !extra.isEmpty()) sb.append(',').append(extra);
    sb.append('}');
  }

  static String historyAppsJson() {
    StringBuilder sb = new StringBuilder(8192);
    String[] activeAcct = new String[] { null };
    List<StItem> yt = smartTubeActiveHistory(20, activeAcct);

    sb.append("{\"ok\":true,\"active_smarttube_account\":").append(js(activeAcct[0])).append(",\"youtube\":[");
    for (int i = 0; i < yt.size(); i++) {
      StItem it = yt.get(i);
      if (i > 0) sb.append(',');
      sb.append("{\"kind\":\"youtube\",\"app\":\"SmartTube\",\"package\":\"org.smarttube.stable\"")
        .append(",\"video_id\":").append(js(it.id))
        .append(",\"title\":").append(js(it.title))
        .append(",\"position_ms\":").append(it.pos)
        .append(",\"duration_ms\":").append(it.dur)
        .append(",\"percent\":").append(it.pct >= 0 ? String.format(Locale.ROOT, "%.1f", it.pct) : "-1")
        .append(",\"open_url\":").append(js("https://www.youtube.com/watch?v=" + it.id))
        .append('}');
    }
    sb.append("],\"films\":[");

    boolean[] firstFilm = new boolean[] { true };
    Map<String, Integer> checked = new LinkedHashMap<>();
    checked.put("smarttube", yt.size());

    // 1. Zona (mobi.zona)
    int zonaCnt = 0;
    try {
      List<ZonaItem> zlist = zonaHistoryList(15);
      for (ZonaItem zi : zlist) {
        appendFilmJson(sb, firstFilm, zi.title, zi.year, "Zona", ZONA_PKG,
            zi.pos, -1, 0, "https://mobi.zona/movie/" + zi.id, "\"id\":" + js(zi.id));
        zonaCnt++;
      }
    } catch (Throwable ignore) {}
    checked.put("zona", zonaCnt);

    // 2. NUM/KT Video Player (net.gtvbox.videoplayer)
    int gtvCnt = 0;
    try {
      File db = new File("/data/data/net.gtvbox.videoplayer/databases/gtvbox");
      if (db.isFile()) {
        Sh q = sh(3000, "/system/bin/sqlite3", "-readonly", "-separator", "\t", db.getAbsolutePath(),
            "SELECT url, start, lastviewed FROM resume ORDER BY lastviewed DESC LIMIT 12;");
        if (q.code == 0 && q.out != null) {
          for (String line : q.out.split("\n")) {
            String[] cols = line.split("\t", -1);
            if (cols.length < 3 || cols[0].trim().isEmpty()) continue;
            String[] yr = new String[] { "" };
            String clean = cleanVideoFilename(cols[0].trim(), yr);
            long posMs = -1, lastMs = 0;
            try { posMs = Long.parseLong(cols[1].trim()) * 1000L; } catch (Exception ignore) {}
            try { lastMs = Long.parseLong(cols[2].trim()) * 1000L; } catch (Exception ignore) {}
            appendFilmJson(sb, firstFilm, clean, yr[0], "Vimu/GTVBox", "net.gtvbox.videoplayer",
                posMs, -1, lastMs, null, "\"raw_title\":" + js(cols[0].trim()));
            gtvCnt++;
          }
        }
      }
    } catch (Throwable ignore) {}
    checked.put("gtvbox", gtvCnt);

    // 3. NUM (ru.yourok.num) history.list (TMDB IDs; bridge.py resolves titles via TMDB)
    int numCnt = 0;
    try {
      File nf = new File("/data/data/ru.yourok.num/files/history.list");
      if (nf.isFile()) {
        org.json.JSONObject root = new org.json.JSONObject(readFileUtf8(nf));
        org.json.JSONArray arr = root.optJSONArray("list");
        if (arr != null) {
          for (int i = 0; i < arr.length() && numCnt < 12; i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            int tid = o.optInt("id", 0);
            if (tid <= 0) continue;
            String mt = "tv".equals(o.optString("media_type", "movie")) ? "tv" : "movie";
            String rd = o.optString("release_date", "");
            String yr = rd.length() >= 4 ? rd.substring(0, 4) : "";
            String url = "seena://" + mt + "/" + tid + "/" + mt;
            appendFilmJson(sb, firstFilm, "", yr, "NUM", "ru.yourok.num",
                -1, -1, 0, url, "\"tmdb_id\":" + tid + ",\"media_type\":" + js(mt));
            numCnt++;
          }
        }
      }
    } catch (Throwable ignore) {}
    checked.put("num", numCnt);

    // 4. Seena (com.seena.app) episode_watch.xml (TMDB IDs + season/episode/position)
    int seenaCnt = 0;
    try {
      File sf = new File("/data/data/com.seena.app/shared_prefs/episode_watch.xml");
      if (sf.isFile()) {
        String xml = readFileUtf8(sf);
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile(
            "<string name=\"(tv|movie):(\\d+)\">([^<]*)</string>").matcher(xml);
        while (sm.find() && seenaCnt < 10) {
          String mt = sm.group(1);
          int tid = Integer.parseInt(sm.group(2));
          String j = xmlUnescape(sm.group(3));
          long bestU = 0, bestP = -1, bestD = -1; String bestEp = "";
          try {
            org.json.JSONObject obj = new org.json.JSONObject(j);
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
              String k = keys.next();
              org.json.JSONObject ep = obj.optJSONObject(k);
              if (ep == null) continue;
              long u = ep.optLong("u", 0);
              if (u >= bestU) {
                bestU = u; bestEp = k;
                bestP = ep.optLong("p", -1) >= 0 ? ep.optLong("p") * 1000L : -1;
                bestD = ep.optLong("d", -1) > 0 ? ep.optLong("d") * 1000L : -1;
              }
            }
          } catch (Throwable ignore) {}
          String url = "seena://" + mt + "/" + tid + "/" + mt;
          appendFilmJson(sb, firstFilm, "", "", "Seena", "com.seena.app",
              bestP, bestD, bestU, url,
              "\"tmdb_id\":" + tid + ",\"media_type\":" + js(mt) + ",\"episode\":" + js(bestEp));
          seenaCnt++;
        }
      }
    } catch (Throwable ignore) {}
    checked.put("seena", seenaCnt);

    // 5. HDRezka (ru.astroapps.hdrezka) watching_history_table
    int rezkaCnt = 0;
    try {
      File db = new File("/data/data/ru.astroapps.hdrezka/databases/hdrezka.db");
      if (db.isFile()) {
        Sh q = sh(3000, "/system/bin/sqlite3", "-readonly", "-separator", "\t", db.getAbsolutePath(),
            "SELECT movie_id, IFNULL(season,''), IFNULL(episode,''), last_position FROM watching_history_table ORDER BY id DESC LIMIT 10;");
        if (q.code == 0 && q.out != null) {
          for (String line : q.out.split("\n")) {
            String[] cols = line.split("\t", -1);
            if (cols.length < 4 || cols[0].trim().isEmpty()) continue;
            long posMs = -1;
            try { posMs = Long.parseLong(cols[3].trim()); } catch (Exception ignore) {}
            String ep = (!cols[1].isEmpty() || !cols[2].isEmpty()) ? ("S" + cols[1] + "E" + cols[2]) : "";
            appendFilmJson(sb, firstFilm, "HDRezka #" + cols[0].trim() + (ep.isEmpty() ? "" : " " + ep),
                "", "HDRezka", "ru.astroapps.hdrezka", posMs, -1, 0, null,
                "\"rezka_id\":" + js(cols[0].trim()) + (ep.isEmpty() ? "" : ",\"episode\":" + js(ep)));
            rezkaCnt++;
          }
        }
      }
    } catch (Throwable ignore) {}
    checked.put("hdrezka", rezkaCnt);

    // 6. LazyMedia Deluxe (com.lazycatsoftware.lmd) articles
    int lmdCnt = 0;
    try {
      File db = new File("/data/data/com.lazycatsoftware.lmd/databases/data.db");
      if (db.isFile()) {
        Sh q = sh(3000, "/system/bin/sqlite3", "-readonly", "-separator", "\t", db.getAbsolutePath(),
            "SELECT title, time_added FROM articles WHERE typearticle='V' AND title!='' ORDER BY time_added DESC LIMIT 8;");
        if (q.code == 0 && q.out != null) {
          for (String line : q.out.split("\n")) {
            String[] cols = line.split("\t", -1);
            if (cols.length < 2 || cols[0].trim().isEmpty()) continue;
            long ts = 0;
            try { ts = Long.parseLong(cols[1].trim()); } catch (Exception ignore) {}
            appendFilmJson(sb, firstFilm, cols[0].trim(), "", "LazyMedia Deluxe", "com.lazycatsoftware.lmd",
                -1, -1, ts, null, null);
            lmdCnt++;
          }
        }
      }
    } catch (Throwable ignore) {}
    checked.put("lmd", lmdCnt);

    // 7. Lampa (top.rootu.lampa) fav.history / fav.continued
    int lampaCnt = 0;
    try {
      File lf = new File("/data/data/top.rootu.lampa/shared_prefs/top.rootu.lampa_preferences.xml");
      if (lf.isFile()) {
        String xml = readFileUtf8(lf);
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile(
            "<string name=\"fav\">([^<]*)</string>").matcher(xml);
        if (lm.find()) {
          org.json.JSONObject fav = new org.json.JSONObject(xmlUnescape(lm.group(1)));
          org.json.JSONArray cards = fav.optJSONArray("card");
          if (cards != null) {
            for (int i = 0; i < cards.length() && lampaCnt < 10; i++) {
              org.json.JSONObject c = cards.optJSONObject(i);
              if (c == null) continue;
              String title = c.optString("title", c.optString("name", "")).trim();
              if (title.isEmpty()) continue;
              String rd = c.optString("release_date", c.optString("first_air_date", ""));
              String yr = rd.length() >= 4 ? rd.substring(0, 4) : "";
              appendFilmJson(sb, firstFilm, title, yr, "Lampa", "top.rootu.lampa", -1, -1, 0, null, null);
              lampaCnt++;
            }
          }
        }
      }
    } catch (Throwable ignore) {}
    checked.put("lampa", lampaCnt);

    sb.append("],\"sources_checked\":{");
    boolean firstSrc = true;
    for (Map.Entry<String, Integer> en : checked.entrySet()) {
      if (!firstSrc) sb.append(',');
      firstSrc = false;
      sb.append(js(en.getKey())).append(':').append(en.getValue());
    }
    sb.append("}}");
    return sb.toString();
  }

}
