// SPDX-License-Identifier: Apache-2.0
// Syntactic analysis of Java sources by javac, without compiling them.
//
// Used by the tests of the low-code engine (tests/unit/dag/codegen_checks.py) to
// check the generated Java Spark and Flink code: the Spark and Flink jars are not
// available, so it stops at syntactic analysis (JavacTask.parse).
//
// Usage: java JavaSyntax.java <file.java>...
// Output, per file:
//   FILE <path>
//   ERROR <message>          (one line per syntax error)
//   SHAPE <tree nodes, identifier and member names, without the literals>
//   STRING <string literal, in base64 UTF-8>   (one line per literal)

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

public class JavaSyntax {
    public static void main(String[] args) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        StandardJavaFileManager files =
                compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
        for (String path : args) {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            JavacTask task = (JavacTask) compiler.getTask(
                    null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjects(path));
            StringBuilder shape = new StringBuilder();
            List<String> strings = new ArrayList<>();
            for (CompilationUnitTree unit : task.parse()) {
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void scan(Tree tree, Void unused) {
                        if (tree != null) {
                            shape.append(tree.getKind()).append(' ');
                            if (tree instanceof IdentifierTree id) {
                                shape.append(id.getName()).append(' ');
                            } else if (tree instanceof MemberSelectTree member) {
                                shape.append(member.getIdentifier()).append(' ');
                            } else if (tree instanceof LiteralTree literal
                                    && literal.getValue() instanceof String value) {
                                strings.add(value);
                            }
                        }
                        return super.scan(tree, unused);
                    }
                }.scan(unit, null);
            }
            System.out.println("FILE " + path);
            for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                if (d.getKind() == Diagnostic.Kind.ERROR) {
                    System.out.println("ERROR " + d.getLineNumber() + ": "
                            + d.getMessage(null).replace('\n', ' '));
                }
            }
            System.out.println("SHAPE " + shape);
            for (String value : strings) {
                System.out.println("STRING " + Base64.getEncoder().encodeToString(
                        value.getBytes(StandardCharsets.UTF_8)));
            }
        }
    }
}
