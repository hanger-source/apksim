import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Android integration points in the OpenJFX 26 web and graphics modules.
 * Leave the distribution intact and write to their respective patches. */
class OpenJfxAndroid {
  public static void main(String[] args) throws Exception {
    Path out = Path.of(args[1]);
    try (var jar = new ZipFile(args[0])) {
      patch(jar, out, "com/sun/webkit/network/NetworkContext.class", OpenJfxAndroid::navigation);
      for (String loader : new String[] {"URLLoader", "HTTP2Loader"}) {
        patch(jar, out, "com/sun/webkit/network/" + loader + ".class", type -> {
          transport(type);
          errors(type);
        });
      }
      patch(jar, out, "com/sun/webkit/graphics/ScrollBarTheme.class", OpenJfxAndroid::touchScrollbars);
      patternLayers(jar, out);
      patch(jar, out, "com/sun/javafx/webkit/prism/WCMediaPlayerImpl.class", OpenJfxAndroid::videoCover);
      patch(jar, out, "com/sun/javafx/webkit/prism/WCImageImpl.class", OpenJfxAndroid::imageTextures);
    }
    try (var graphics = new ZipFile(args[2])) {
      patch(graphics, Path.of(args[3]), "com/sun/prism/sw/SWGraphics.class",
          type -> type.interfaces.add("com/sun/prism/sw/SoftwareMaskGraphics"));
    }
  }

  // Keep WebKit's cached texture, lock/unlock and disposal paths intact.
  // Paired calls use the same origin for the upload and every source crop.
  private static void imageTextures(ClassNode type) {
    int uploads = 0, draws = 0;
    for (var method : type.methods) {
      if (!method.name.equals("draw")) continue;
      for (var op : method.instructions) {
        if (!(op instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEINTERFACE) continue;
        if (call.owner.equals("com/sun/prism/ResourceFactory") && call.name.equals("createTexture")
            && call.desc.equals("(Lcom/sun/prism/Image;Lcom/sun/prism/Texture$Usage;Lcom/sun/prism/Texture$WrapMode;)Lcom/sun/prism/Texture;")) {
          uploads++;
        } else if (call.owner.equals("com/sun/prism/Graphics") && call.name.equals("drawTexture")
            && call.desc.equals("(Lcom/sun/prism/Texture;FFFFFFFF)V")) {
          draws++;
        } else continue;
        call.setOpcode(Opcodes.INVOKESTATIC);
        call.itf = false;
        call.desc = "(L" + call.owner + ";" + call.desc.substring(1);
        call.owner = "com/sun/prism/WebImageTexture";
      }
    }
    if (uploads != 2 || draws != 2) throw new IllegalStateException("WebKit image texture path changed");
  }

  // A VIDEO without a decoded frame is transparent over the page's own
  // cover or background. The texture-present path (and its unlock) stays intact.
  private static void videoCover(ClassNode type) {
    var render = type.methods.stream().filter(m -> m.name.equals("renderImpl")).findFirst().orElseThrow();
    for (var op : render.instructions) {
      if (op instanceof LdcInsnNode ld && ld.cst instanceof String message && message.contains("draw black rect"))
        ld.cst = message.replace("draw black rect", "keep page background");
      if (op instanceof FieldInsnNode color && color.getOpcode() == Opcodes.GETSTATIC
          && color.owner.equals("com/sun/prism/paint/Color") && color.name.equals("BLACK")) {
        color.name = "TRANSPARENT";
        return;
      }
    }
    throw new IllegalStateException("WebKit empty video frame changed");
  }

  // OpenJFX resets the operator inside a transparency group, but the
  // pattern command can inherit the group's destination-in a second time.
  // Carry the group operator through the normal save/clip/restore stack.
  private static void patternLayers(ZipFile jar, Path out) throws Exception {
    String context = "com/sun/javafx/webkit/prism/WCGraphicsPrismContext";
    String state = context + "$ContextState";
    String field = "layerCompositeOperation";
    patch(jar, out, state + ".class", type -> {
      type.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, field, "I", null, null));
      var copy = type.methods.stream().filter(m -> m.name.equals("<init>") &&
          m.desc.equals("(L" + state + ";)V")).findFirst().orElseThrow();
      var init = new InsnList();
      init.add(new VarInsnNode(Opcodes.ALOAD, 0));
      init.add(new VarInsnNode(Opcodes.ALOAD, 1));
      init.add(new FieldInsnNode(Opcodes.GETFIELD, state, field, "I"));
      init.add(new FieldInsnNode(Opcodes.PUTFIELD, state, field, "I"));
      var end = java.util.Arrays.stream(copy.instructions.toArray())
          .filter(i -> i.getOpcode() == Opcodes.RETURN).findFirst().orElseThrow();
      copy.instructions.insertBefore(end, init);
    });
    patch(jar, out, context + "$TransparencyLayer.class", type -> {
      var init = type.methods.stream().filter(m -> m.name.equals("init")).findFirst().orElseThrow();
      for (var insn : init.instructions) {
        if (insn instanceof FieldInsnNode get && get.getOpcode() == Opcodes.GETFIELD &&
            get.desc.equals("L" + state + ";")) {
          var save = new InsnList();
          save.add(new InsnNode(Opcodes.DUP));
          save.add(new InsnNode(Opcodes.DUP));
          save.add(new FieldInsnNode(Opcodes.GETFIELD, state, "compositeOperation", "I"));
          save.add(new FieldInsnNode(Opcodes.PUTFIELD, state, field, "I"));
          init.instructions.insert(get, save);
          return;
        }
      }
      throw new IllegalStateException("WebKit transparency layer state changed");
    });
    String pattern;
    try (var bytes = jar.getInputStream(jar.getEntry(context + ".class"))) {
      var wc = new ClassNode();
      new ClassReader(bytes).accept(wc, 0);
      var draw = wc.methods.stream().filter(m -> m.name.equals("drawPattern")).findFirst().orElseThrow();
      pattern = java.util.Arrays.stream(draw.instructions.toArray())
          .filter(i -> i instanceof MethodInsnNode call && call.name.equals("paint"))
          .map(i -> ((MethodInsnNode)i).owner).findFirst().orElseThrow();
    }
    patch(jar, out, context + "$Composite.class", type -> {
      var paint = type.methods.stream().filter(m -> m.name.equals("paint") &&
          m.desc.equals("(Lcom/sun/prism/Graphics;)V")).findFirst().orElseThrow();
      for (var insn : paint.instructions) {
        if (insn instanceof MethodInsnNode call && call.name.equals("getCompositeOperation")) {
          var before = new InsnList();
          before.add(new InsnNode(Opcodes.DUP));
          before.add(new FieldInsnNode(Opcodes.GETFIELD, state, field, "I"));
          before.add(new InsnNode(Opcodes.SWAP));
          paint.instructions.insertBefore(call, before);
          var after = new InsnList();
          after.add(new VarInsnNode(Opcodes.ALOAD, 0));
          after.add(new TypeInsnNode(Opcodes.INSTANCEOF, pattern));
          after.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "javafx/scene/web/AndroidMasks",
              "composite", "(IIZ)I", false));
          paint.instructions.insert(call, after);
          return;
        }
      }
      throw new IllegalStateException("WebKit pattern composite changed");
    });
  }

  private static void patch(ZipFile jar, Path out, String entry, Consumer<ClassNode> edit) throws Exception {
    var type = new ClassNode();
    try (var stream = jar.getInputStream(jar.getEntry(entry))) {
      new ClassReader(stream).accept(type, 0);
    }
    edit.accept(type);
    var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    type.accept(writer);
    Path result = out.resolve(entry);
    Files.createDirectories(result.getParent());
    Files.write(result, writer.toByteArray());
  }

  // WebKit reserves this width for both painting and hit testing. Hiding the
  // JavaFX node alone leaves part of every horizontal scroller unclickable.
  // OpenJFX treats setThickness(0) as an unset desktop theme and returns 12.
  private static void touchScrollbars(ClassNode type) {
    var method = type.methods.stream().filter(m -> m.name.equals("getThickness") && m.desc.equals("()I"))
        .findFirst().orElseThrow();
    method.instructions.clear();
    if (method.localVariables != null) method.localVariables.clear();
    method.instructions.add(new InsnNode(Opcodes.ICONST_0));
    method.instructions.add(new InsnNode(Opcodes.IRETURN));
  }

  // Keep the loader's cookies, redirects, endpoint verification and connection
  // pool. Supply host trust only on WebKit's own builder or HTTPS connection.
  private static void transport(ClassNode type) {
    boolean http2 = type.name.endsWith("/HTTP2Loader");
    String owner = http2 ? "java/net/http/HttpClient" : "java/net/URL";
    String factory = http2 ? "newBuilder" : "openConnection";
    String result = http2 ? "Ljava/net/http/HttpClient$Builder;" : "Ljava/net/URLConnection;";
    for (var method : type.methods) {
      for (var op : method.instructions) {
        if (op instanceof MethodInsnNode call && call.owner.equals(owner)
            && call.name.equals(factory) && call.desc.equals("()" + result)) {
          method.instructions.insert(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
              "javafx/scene/web/AndroidTls", "configure", "(" + result + ")" + result));
          return;
        }
      }
    }
    throw new IllegalStateException("Missing WebKit transport in " + type.name);
  }

  // WebKit dispatches the frame and resource callbacks synchronously from
  // twkDidFail. Carry the verb only during this dispatch, never key it by URL.
  private static void errors(ClassNode type) {
    String helper = "com/sun/webkit/network/AndroidDelivery";
    if (type.name.endsWith("/HTTP2Loader")) {
      var fail = type.methods.stream().filter(m -> m.name.equals("didFail")
          && m.desc.equals("(Ljava/lang/Throwable;)Ljava/lang/Void;")).findFirst().orElseThrow();
      var start = new InsnList();
      start.add(new VarInsnNode(Opcodes.ALOAD, 1));
      start.add(new MethodInsnNode(Opcodes.INVOKESTATIC, helper, "cause",
          "(Ljava/lang/Throwable;)Ljava/lang/Throwable;"));
      start.add(new VarInsnNode(Opcodes.ASTORE, 1));
      fail.instructions.insert(start);
    }
    int failures = 0, responses = 0;
    for (var method : type.methods) {
      for (var insn : method.instructions) {
        if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC) continue;
        if (call.name.equals("twkDidFail") && call.desc.equals("(ILjava/lang/String;Ljava/lang/String;J)V")) {
          failures++;
          call.name = "failed";
        } else if (call.name.equals("twkDidReceiveResponse")
            && call.desc.equals("(ILjava/lang/String;Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;J)V")) {
          responses++;
          call.name = "response";
          method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
          method.instructions.insertBefore(call, new FieldInsnNode(Opcodes.GETFIELD, type.name, "webPage", "Lcom/sun/webkit/WebPage;"));
          call.desc = call.desc.replace(")V", "Lcom/sun/webkit/WebPage;)V");
        } else continue;
        method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.insertBefore(call, new FieldInsnNode(Opcodes.GETFIELD, type.name, "method", "Ljava/lang/String;"));
        call.owner = helper;
        call.desc = call.desc.replace(")V", "Ljava/lang/String;)V");
      }
    }
    if (failures != 1 || responses != 1)
      throw new IllegalStateException("WebKit response dispatch changed in " + type.name);
  }

  // Both HTTP loaders share one dispatch point. Android supplies the main
  // resource or the additional headers for exactly one view navigation.
  private static void navigation(ClassNode type) {
    var method = type.methods.stream().filter(m -> m.name.equals("fwkLoad") && m.desc.startsWith(
        "(Lcom/sun/webkit/WebPage;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;")).findFirst().orElseThrow();
    var code = new InsnList();
    // An inline Android document supplies the main resource itself. Other
    // requests keep their normal WebKit loader, cache and origin checks.
    var network = new LabelNode();
    code.add(new VarInsnNode(Opcodes.ALOAD, 0));
    code.add(new VarInsnNode(Opcodes.ILOAD, 1));
    code.add(new VarInsnNode(Opcodes.ALOAD, 2));
    code.add(new VarInsnNode(Opcodes.ALOAD, 3));
    code.add(new VarInsnNode(Opcodes.LLOAD, 6));
    String loader = "com/sun/webkit/network/URLLoaderBase";
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/sun/webkit/network/AndroidDocument", "load",
        "(Lcom/sun/webkit/WebPage;ZLjava/lang/String;Ljava/lang/String;J)L" + loader + ";"));
    code.add(new InsnNode(Opcodes.DUP));
    code.add(new JumpInsnNode(Opcodes.IFNULL, network));
    code.add(new InsnNode(Opcodes.ARETURN));
    code.add(network);
    code.add(new FrameNode(Opcodes.F_SAME1, 0, null, 1, new Object[] {loader}));
    code.add(new InsnNode(Opcodes.POP));
    for (int i : new int[] {0, 2, 3, 4}) code.add(new VarInsnNode(Opcodes.ALOAD, i));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "javafx/scene/web/AndroidNavigation", "headers",
        "(Lcom/sun/webkit/WebPage;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"));
    code.add(new VarInsnNode(Opcodes.ASTORE, 4));
    method.instructions.insert(code);
  }
}
