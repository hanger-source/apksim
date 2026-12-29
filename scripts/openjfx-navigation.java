import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** Android integration points in the OpenJFX 26 web module. Write the
 * adapted classes into the module patch, leaving the distribution intact. */
class OpenJfxNavigation {
  public static void main(String[] args) throws Exception {
    Path out = Path.of(args[1]);
    try (var jar = new ZipFile(args[0])) {
      patch(jar, out, "com/sun/webkit/network/NetworkContext.class", OpenJfxNavigation::navigation);
      for (String loader : new String[] {"URLLoader", "HTTP2Loader"}) {
        patch(jar, out, "com/sun/webkit/network/" + loader + ".class", OpenJfxNavigation::errors);
      }
    }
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

  private static void navigation(ClassNode type) {
    var method = type.methods.stream().filter(m -> m.name.equals("fwkLoad") && m.desc.startsWith(
        "(Lcom/sun/webkit/WebPage;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;")).findFirst().orElseThrow();
    var code = new InsnList();
    for (int i : new int[] {0, 2, 3, 4}) code.add(new VarInsnNode(Opcodes.ALOAD, i));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "javafx/scene/web/AndroidNavigation", "headers",
        "(Lcom/sun/webkit/WebPage;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"));
    code.add(new VarInsnNode(Opcodes.ASTORE, 4));
    method.instructions.insert(code);
  }
}
