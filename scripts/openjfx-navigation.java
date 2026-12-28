import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/** OpenJFX 26 exposes load(String) only. Apply the per-view navigation fields at
 * the single WebKit dispatch point shared by its HTTP/1 and HTTP/2 loaders.
 * Write a patch module alongside the runtime. The input distribution stays untouched. */
class OpenJfxNavigation {
  public static void main(String[] args) throws Exception {
    String entry = "com/sun/webkit/network/NetworkContext.class";
    var type = new ClassNode();
    try (var jar = new ZipFile(args[0])) {
      new ClassReader(jar.getInputStream(jar.getEntry(entry))).accept(type, 0);
    }
    var method = type.methods.stream().filter(m -> m.name.equals("fwkLoad") && m.desc.startsWith(
        "(Lcom/sun/webkit/WebPage;ZLjava/lang/String;Ljava/lang/String;Ljava/lang/String;")).findFirst().orElseThrow();
    var code = new InsnList();
    for (int i : new int[] {0, 2, 3, 4}) code.add(new VarInsnNode(Opcodes.ALOAD, i));
    code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "javafx/scene/web/AndroidNavigation", "headers",
        "(Lcom/sun/webkit/WebPage;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"));
    code.add(new VarInsnNode(Opcodes.ASTORE, 4));
    method.instructions.insert(code);
    var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
    type.accept(writer);
    Path result = Path.of(args[1]).resolve(entry);
    Files.createDirectories(result.getParent());
    Files.write(result, writer.toByteArray());
  }
}
