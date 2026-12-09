// SPDX-License-Identifier: Apache-2.0
// Analyse syntaxique de sources Java par javac, sans les compiler.
//
// Utilisé par les tests du moteur low-code (tests/unit/dag/codegen_checks.py) pour
// vérifier le code Java Spark et Flink généré : les jars Spark et Flink ne sont pas
// disponibles, on s'arrête donc à l'analyse syntaxique (JavacTask.parse).
//
// Usage : java JavaSyntax.java <fichier.java>...
// Sortie, par fichier :
//   FILE <chemin>
//   ERROR <message>          (une ligne par erreur de syntaxe)
//   SHAPE <nœuds de l'arbre, noms d'identifiants et de membres, sans les littéraux>
//   STRING <littéral chaîne, en base64 UTF-8>   (une ligne par littéral)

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
