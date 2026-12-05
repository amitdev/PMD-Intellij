package com.intellij.plugins.bodhi.pmd.core;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import net.sourceforge.pmd.lang.Language;
import net.sourceforge.pmd.lang.LanguageRegistry;

import java.util.List;
import java.util.Set;

public class CodeLineCounterTest extends BasePlatformTestCase {

    public void testCountsJavaCodeLines() {
        PsiFile file = myFixture.configureByText("A.java", """
                // header comment
                package p;

                /**
                 * Javadoc
                 */
                public class A { // trailing comment
                    /* block */ int x = 1;
                    String s = \"""
                        text
                        \""";
                }
                """);
        // code lines: the package line, the class line, the field x, the 3 lines of the text block and the closing brace
        assertEquals(7, CodeLineCounter.countCodeLines(file));
    }

    public void testCountsKotlinCodeLines() {
        PsiFile file = myFixture.configureByText("B.kt", "/** KDoc */\nfun f() {\n    // c\n    val x = 1\n}\n");
        assertEquals(3, CodeLineCounter.countCodeLines(file));
    }

    public void testEmptyFileIsZero() {
        PsiFile file = myFixture.configureByText("C.java", "// only comment\n\n");
        assertEquals(0, CodeLineCounter.countCodeLines(file));
    }

    public void testLargeFileIsCountedInLinearTime() {
        int methods = 2_500;
        StringBuilder text = new StringBuilder("class Large {\n");
        for (int i = 0; i < methods; i++) {
            text.append("    // method ").append(i).append('\n')
                .append("    int m").append(i).append("() {\n")
                .append("        return ").append(i).append(";\n")
                .append("    }\n");
        }
        text.append("}\n");
        PsiFile file = myFixture.configureByText("Large.java", text.toString());

        long start = System.nanoTime();
        int count = CodeLineCounter.countCodeLines(file);
        long millis = (System.nanoTime() - start) / 1_000_000;

        // per method 3 code lines (the comment line does not count), plus the class line and the closing brace
        assertEquals(3 * methods + 2, count);
        // about 10,000 lines: linear takes milliseconds, quadratic took seconds; the limit is generous so CI stays stable
        assertTrue("counting " + count + " code lines took " + millis + " ms", millis < 2_000);
    }

    private static final Set<Language> JAVA = Set.of(LanguageRegistry.PMD.getLanguageById("java"));

    public void testCountsOnlyFilesOfGivenLanguages() {
        PsiFile javaFile = myFixture.addFileToProject("D.java", "class D {\n  int x;\n}\n");
        PsiFile kotlinFile = myFixture.addFileToProject("E.kt", "fun f() {\n}\n");
        assertEquals(3, CodeLineCounter.countCodeLines(List.of(javaFile, kotlinFile), JAVA, new EmptyProgressIndicator()));
    }

    public void testSkipsInvalidFiles() {
        PsiFile javaFile = myFixture.addFileToProject("F.java", "class F {\n}\n");
        PsiFile deleted = myFixture.addFileToProject("G.java", "class G {\n}\n");
        WriteCommandAction.runWriteCommandAction(getProject(), deleted::delete);
        assertEquals(2, CodeLineCounter.countCodeLines(List.of(javaFile, deleted), JAVA, new EmptyProgressIndicator()));
    }

    public void testStopsWhenCancelled() {
        PsiFile javaFile = myFixture.addFileToProject("H.java", "class H {\n}\n");
        EmptyProgressIndicator indicator = new EmptyProgressIndicator();
        indicator.cancel();
        assertThrows(ProcessCanceledException.class,
                () -> CodeLineCounter.countCodeLines(List.of(javaFile), JAVA, indicator));
    }
}
