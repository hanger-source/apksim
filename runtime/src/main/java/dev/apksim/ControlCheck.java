package dev.apksim;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Checks who the control channel lets in (scripts/check-control-auth.sh, on a plain JVM): an HTTP request is never
 * read as commands, and with `--control-token-file` a connection must present the token first. Also what the log
 * shows of a command: typed text by its length, whichever command types it, and the text of `clipboard set` and an `auth`
 * token too. Heap statistics are served here even without Host's loop.
 */
final class ControlCheck {
  private static int failed;

  private static void expect(String what, boolean ok) {
    System.out.println((ok ? "ok   " : "FAIL ") + what);
    if (!ok) failed++;
  }

  /** Sends text and returns the first line answered, or null when the server closed without one. */
  private static String say(int port, String text) throws Exception {
    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
      s.setSoTimeout(3000);
      OutputStream out = s.getOutputStream();
      out.write(text.getBytes(StandardCharsets.UTF_8));
      out.flush();
      return new BufferedReader(new InputStreamReader(s.getInputStream())).readLine();
    } catch (java.net.SocketException e) {
      return null;  // reset: closed with our bytes unread
    }
  }

  private static String logged(String command) {
    return CommandLog.shown(command.split(" "));
  }

  private static final class Marker {}

  private static void histogram(int port, String token) throws Exception {
    Marker[] held = {new Marker(), new Marker(), new Marker()};
    String name = "[\"" + Marker.class.getName() + "\",3,";
    try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
      s.setSoTimeout(10000);
      BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
      String script = "auth " + token + "\nchecked memory objects wrong\nchecked memory objects\nchecked memory objects live\n";
      s.getOutputStream().write(script.getBytes(StandardCharsets.UTF_8));
      expect("histogram: authenticated", "ok".equals(in.readLine()));
      expect("histogram: bad options fail on the same connection", in.readLine().startsWith("failed error: usage:"));
      String all = in.readLine(), live = in.readLine();
      expect("histogram: held objects counted", all.startsWith("ok {") && all.contains(name) && all.contains("\"live\":false"));
      expect("histogram: held objects survive collection", live.startsWith("ok {") && live.contains(name) && live.contains("\"live\":true"));
      java.lang.ref.Reference.reachabilityFence(held);
    }
  }

  private static void log() {
    for (String k : new String[] {"H", "h", "H shift", "7", "7 shift", "SPACE", "MINUS shift", "AT", "NUMPAD_ADD", "SHIFT_LEFT", "H alt", "H 1 shift", "NUMPAD_7 numlock", "H capslock", "!", "\u00df"}) {
      expect("log: `key " + k + "` is a length", logged("key " + k).equals("key (1 characters)"));
    }
    expect("log: a repeated one its count", logged("key SPACE 3").equals("key (3 characters)"));
    for (String k : new String[] {"ENTER", "NUMPAD_ENTER", "DEL 2", "TAB", "DPAD_LEFT shift", "H ctrl", "H 1 ctrl shift", "7 meta", "NO_SUCH_KEY"}) {
      expect("log: `key " + k + "` types nothing and is shown", logged("key " + k).equals("key " + k));
    }
    expect("log: typed text is a length", logged("type a b").equals("type (3 characters)") && logged("type64 YWI=").equals("type64 (4 Base64 characters)")
        && logged("autofill fill a=b").equals("autofill fill (3 characters)") && logged("devpush p.k abc").equals("devpush p.k (3 characters)")
        && logged("system deliver p.k a=b").equals("system deliver p.k (3 characters)"));
    expect("log: encoded clipboard payloads stay private",
        logged("checked clipboard --base64 set YWJj").equals("checked clipboard --base64"));
    expect("log: clipboard text is a length, all its words", logged("clipboard set hunter2").equals("clipboard set (7 characters)")
        && logged("clipboard set a b c").equals("clipboard set (5 characters)") && logged("checked clipboard set hunter2").equals("checked clipboard set (7 characters)"));
    expect("log: an auth token is a length", logged("auth 0123456789abcdef").equals("auth (16 characters)")
        && logged("checked auth 0123456789abcdef").equals("checked auth (16 characters)"));
    expect("log: reading the clipboard, and a command with nothing after the word, are as sent", logged("clipboard").equals("clipboard")
        && logged("clipboard get").equals("clipboard get") && logged("clipboard set").equals("clipboard set") && logged("auth").equals("auth"));
    expect("log: the reply to an unknown key repeats a name, not a character", CommandLog.unknownKey("NO_SUCH_KEY").equals("unknown key: NO_SUCH_KEY")
        && CommandLog.unknownKey("!").startsWith("unknown key: ") && !CommandLog.unknownKey("!").contains("!")
        && !CommandLog.unknownKey("\u00df").contains("\u00df"));
    expect("log: what a checked command types is hidden too", logged("checked type hunter2").equals("checked type (7 characters)"));
    expect("log: other commands are as sent", logged("tap 1 2").equals("tap 1 2") && logged("autofill off").equals("autofill off")
        && logged("system peers").equals("system peers") && logged("key").equals("key"));
  }

  private static void answers() {
    String no = Answers.failed("no window");
    expect("answers: a marked answer failed, with its text as it was", Answers.isFailed(no) && no.equals("no window"));
    expect("answers: the same text from an app has not failed", !Answers.isFailed("no window") && !Answers.isFailed(null));
    String inner = Answers.failed("not recording");
    expect("answers: a command that answers something else than one it ran has not failed", !Answers.isFailed("rotated: " + inner));
    expect("answers: a later failure takes the mark", Answers.isFailed(Answers.failed("no activity")) && !Answers.isFailed(inner));
    WriteLease lease = new WriteLease();
    WriteLease.Client reader = new WriteLease.Client();
    lease.admit(new WriteLease.Client(), new String[] {"claim"}, 0);
    expect("answers: a write lease's refusal has failed", Answers.isFailed(lease.admit(reader, new String[] {"tap"}, 1)));
    expect("answers: its state has not", !Answers.isFailed(lease.admit(reader, new String[] {"claim", "status"}, 1)));
  }

  public static void main(String[] args) throws Exception {
    log();
    answers();
    expect("an HTTP request line is recognised", Control.looksLikeHttp("POST / HTTP/1.1") && Control.looksLikeHttp("GET /x?y HTTP/1.0"));
    expect("any method, any case, leading space", Control.looksLikeHttp("PROPFIND / HTTP/1.1") && Control.looksLikeHttp(" post /x HTTP/1.1")
        && Control.looksLikeHttp("PRI * HTTP/2.0"));
    expect("commands are not taken for HTTP", !Control.looksLikeHttp("tap 100 200") && !Control.looksLikeHttp("open http://x/")
        && !Control.looksLikeHttp("POST"));
    expect("no token: a command is a command", Control.admit("ping", null) == Control.COMMAND);
    expect("no token: auth is answered, so clients may always send it", Control.admit("auth anything", null) == Control.AUTHENTICATED);
    expect("no token: HTTP is still refused", Control.admit("POST / HTTP/1.1", null) == Control.REFUSED);
    String token = "0123456789abcdef0123456789abcdef";
    expect("token: the right one is let in", Control.admit("auth " + token, token) == Control.AUTHENTICATED);
    expect("token: a wrong one is refused", Control.admit("auth " + token.replace('0', '1'), token) == Control.REFUSED);
    expect("token: a prefix of it is refused", Control.admit("auth " + token.substring(0, 20), token) == Control.REFUSED);
    expect("token: a command without it is refused", Control.admit("quit", token) == Control.REFUSED);
    expect("token: HTTP is refused", Control.admit("POST / HTTP/1.1", token) == Control.REFUSED);

    WriteLease lease = new WriteLease();
    WriteLease.Client writer = new WriteLease.Client(), reader = new WriteLease.Client();
    String[] claim = {"claim"};
    lease.admit(writer, claim, 0);
    expect("the writer renews the lease", lease.admit(writer, new String[] {"tap"}, WriteLease.IDLE - 1) == null);
    expect("other readers do not renew it", lease.admit(reader, new String[] {"activity"}, WriteLease.IDLE) == null
        && lease.admit(reader, claim, WriteLease.IDLE + 1).startsWith("error:")
        && lease.admit(reader, claim, WriteLease.IDLE * 2 - 1).startsWith("ok "));

    WriteLease bound = new WriteLease(true);
    writer = new WriteLease.Client();
    reader = new WriteLease.Client();
    String[] tap = {"tap", "2", "3"};
    WriteLease desktop = new WriteLease(true);
    expect("a desktop drag cannot be taken over in flight",
        desktop.acceptsInput(SimWindow.DOWN, 1) && Answers.isFailed(desktop.admit(writer, claim, 2))
        && desktop.acceptsInput(SimWindow.UP, 3) && "ok".equals(desktop.admit(writer, claim, 4)));
    expect("a writer blocks window input, including queued clicks on release",
        !desktop.acceptsInput(SimWindow.CHAR, 5)
        && "ok".equals(desktop.admit(writer, new String[] {"claim", "release"}, 7))
        && !desktop.acceptsInput(SimWindow.DOWN, 6) && !desktop.acceptsInput(SimWindow.UP, 8)
        && desktop.acceptsInput(SimWindow.WHEEL, 9));
    expect("a bound writer must claim the connection", Answers.isFailed(bound.admit(reader, tap, 0)));
    expect("bound claims do not expose a transferable id", "ok".equals(bound.admit(writer, claim, 1)));
    expect("a bound reader cannot export or replace the clipboard",
        Answers.isFailed(bound.admit(reader, new String[] {"clipboard", "--base64", "get"}, 2))
        && Answers.isFailed(bound.admit(reader, new String[] {"clipboard", "--base64", "set", "YWJj"}, 2))
        && bound.admit(writer, new String[] {"clipboard", "--base64", "get"}, 3) == null);
    expect("a reader observes without disturbing a waiting writer",
        bound.admit(reader, new String[] {"nodes"}, WriteLease.IDLE + 1) == null
        && Answers.isFailed(bound.admit(reader, new String[] {"claim", "--force"}, WriteLease.IDLE + 2))
        && Answers.isFailed(bound.admit(reader, claim, WriteLease.IDLE + 3))
        && Answers.isFailed(bound.admit(reader, new String[] {"claim", "release"}, WriteLease.IDLE + 4))
        && Answers.isFailed(bound.admit(reader, tap, WriteLease.IDLE + 5)));
    bound.disconnected(reader);
    expect("a reader disconnect leaves the writer active", bound.admit(writer, tap) == null);
    bound.disconnected(writer);
    expect("a new claimant can write after the writer leaves",
        "ok".equals(bound.admit(reader, claim)) && bound.admit(reader, tap) == null
        && Answers.isFailed(bound.admit(writer, tap)));

    Path dir = Files.createTempDirectory("control-check");
    System.setProperty("java.io.tmpdir", dir.toString());
    Path file = dir.resolve("token");
    Files.writeString(file, token + "\n");
    boolean threw = false;
    try {
      Control.readToken(dir.resolve("missing").toString());
    } catch (java.io.IOException e) {
      threw = true;
    }
    expect("a token file that cannot be read stops the channel from opening", threw);
    Files.writeString(dir.resolve("short"), "abc\n");
    threw = false;
    try {
      Control.readToken(dir.resolve("short").toString());
    } catch (java.io.IOException e) {
      threw = true;
    }
    expect("a short token is refused", threw);

    Control.start(0, file.toString());
    int port = Integer.parseInt(Files.readString(dir.resolve("control.port")).strip());
    histogram(port, token);
    expect("over the socket: the token is answered ok", "ok".equals(say(port, "auth " + token + "\n")));
    expect("over the socket: after the token, a stream command is served, not refused",
        "ok".equals(say(port, "auth " + token + "\nrelaywatch\n")));
    String refused = say(port, "quit\n");
    expect("over the socket: a command without the token gets an error and nothing else", refused != null && refused.startsWith("error:"));
    expect("over the socket: a wrong token gets an error", String.valueOf(say(port, "auth wrong-wrong-wrong-wrong\n")).startsWith("error:"));
    String page = "POST / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nOrigin: https://example.invalid\r\nContent-Type: text/plain\r\n"
        + "Content-Length: 5\r\n\r\nquit\n";
    expect("over the socket: a web page's POST is closed with no answer, its body unread", say(port, page) == null);
    System.out.println(failed == 0 ? "control check: all passed" : "control check: " + failed + " failed");
    System.exit(failed == 0 ? 0 : 1);
  }
}
