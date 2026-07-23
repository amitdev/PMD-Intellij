package com.intellij.plugins.bodhi.pmd.annotator;

import com.intellij.codeInsight.daemon.impl.actions.SuppressFix;
import com.intellij.codeInspection.InspectionManager;
import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.lang.annotation.AnnotationBuilder;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.ExternalAnnotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter;
import com.intellij.openapi.diagnostic.ControlFlowException;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DefaultProjectFactory;
import com.intellij.openapi.util.TextRange;
import com.intellij.plugins.bodhi.pmd.PMDProjectComponent;
import com.intellij.plugins.bodhi.pmd.annotator.langversion.ManagedLanguageVersionResolver;
import com.intellij.plugins.bodhi.pmd.core.PMDResultCollector;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import net.sourceforge.pmd.lang.Language;
import net.sourceforge.pmd.lang.LanguageRegistry;
import net.sourceforge.pmd.lang.rule.Rule;
import net.sourceforge.pmd.reporting.RuleViolation;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Display PMD violations in the editor and in the problem view
 */
public abstract class PMDExternalLanguageAnnotator extends ExternalAnnotator<FileInfo, PMDAnnotations> {

    private static final Set<String> failedFileRuleSets = ConcurrentHashMap.newKeySet();

    protected final Language language;
    protected final Logger logger;

    protected PMDExternalLanguageAnnotator(String languageId) {
        this.language = LanguageRegistry.PMD.getLanguageById(languageId);
        this.logger = Logger.getInstance(getClass());
    }

    @Override
    public FileInfo collectInformation(@NotNull PsiFile file, @NotNull Editor editor, boolean hasErrors) {
        return new FileInfo(
                file,
                editor.getDocument(),
                new ManagedLanguageVersionResolver().resolveWithLang(language, file));
    }

    @Override
    public @Nullable PMDAnnotations doAnnotate(FileInfo info) {
        PMDProjectComponent projectComponent = info.getProject().getService(PMDProjectComponent.class);

        Set<String> inEditorAnnotationActiveRuleSets = projectComponent.getInEditorAnnotationRuleSets().stream()
                .filter(ruleSetPath -> isRuleSetForGivenFile(info, ruleSetPath))
                .collect(Collectors.toSet());

        if (inEditorAnnotationActiveRuleSets.isEmpty()) {
            return null;
        }

        PMDResultCollector collector = new PMDResultCollector();
        PMDAnnotationRenderer renderer = new PMDAnnotationRenderer();
        for (String ruleSetPath : inEditorAnnotationActiveRuleSets) {
            if (isRuleSetForGivenFile(info, ruleSetPath)) {
                String failureKey = info.file().getViewProvider().getVirtualFile().getPath() + '|' + ruleSetPath;
                try {
                    collector.runPMDAndGetResultsForSingleFileNew(
                            info.file(),
                            info.languageVersion(),
                            ruleSetPath,
                            projectComponent,
                            renderer);
                    failedFileRuleSets.remove(failureKey);
                } catch (Exception | StackOverflowError e) {
                    if (e instanceof ControlFlowException || e instanceof CancellationException) {
                        throw e;
                    }
                    if (failedFileRuleSets.add(failureKey)) {
                        logger.warn("PMD failed on %s with ruleset %s: %s".formatted(info.file().getName(), ruleSetPath, e));
                    }
                    logger.debug(e);
                }
            }
        }

        return renderer.getResult(info.document());
    }

    private static boolean isRuleSetForGivenFile(FileInfo info, String ruleSetPath) {
        // This is a very basic check to see if RuleSet applies to the file:
        // it assumes the language id (e.g. "java" or "kotlin") is exclusively part of rule set path
        // (e.g. /category/java/bestpractices.xml or /home/user/jpinpoint-java-rules.xml).
        // This can fail if for (unexpected?) paths like: /home/user/kotlin/jpinpoint-java-rules.xml
        return ruleSetPath.contains(info.languageVersion().getLanguage().getId());
    }

    @Override
    public void apply(@NotNull PsiFile file, PMDAnnotations annotationResult, @NotNull AnnotationHolder holder) {
        if (annotationResult == null) {
            return;
        }

        final List<RuleViolation> violations = annotationResult.report().getViolations();
        if(violations.isEmpty()) {
            return;
        }

        final InspectionManager inspectionManager = InspectionManager.getInstance(file.getProject());

        Document document = annotationResult.document();
        for (RuleViolation violation : violations) {
            int startLineOffset = document.getLineStartOffset(violation.getBeginLine()-1);
            int endOffset = violation.getEndLine() - violation.getBeginLine() > 5 // Only mark first line for long violations
                    ? document.getLineEndOffset(violation.getBeginLine()-1)
                    : document.getLineStartOffset(violation.getEndLine()-1) + violation.getEndColumn();

            final int startOffset = startLineOffset + violation.getBeginColumn() - 1;
            final PsiElement psiElement = file.findElementAt(startOffset);

            try {
                final Rule rule = violation.getRule();
                final TextRange range = TextRange.create(startOffset, endOffset);

                final String pmdSuffix = "PMD: ";

                AnnotationBuilder annotationBuilder = holder.newAnnotation(
                        getSeverity(violation),
                        pmdSuffix + violation.getDescription())
                        .tooltip(pmdSuffix + rule.getName() +
                                "<p>" +
                                violation.getDescription() +
                                "</p>" +
                                "<p>" + DocMarkdownToHtmlConverter.convert(
                                        DefaultProjectFactory.getInstance().getDefaultProject(),
                                        rule.getDescription())
                                + "</p>")
                        .range(range)
                        .needsUpdateOnTyping(true);

                if(psiElement != null) {
                    final SuppressFix suppressFix = new SuppressFix("PMD." + rule.getName());
                    annotationBuilder = annotationBuilder.newLocalQuickFix(
                                    suppressFix,
                                    inspectionManager.createProblemDescriptor(
                                            psiElement,
                                            pmdSuffix + rule.getName(),
                                            suppressFix,
                                            getProblemHighlightType(violation),
                                            false))
                            .range(range)
                            .registerFix();
                }

                annotationBuilder
                        .withFix(new SupressIntentionAction(violation))
                        .create();
            } catch(IllegalArgumentException e) {
                // Catching "Invalid range specified" from TextRange.create thrown when file has been updated while analyzing
                logger.warn("Error while annotating file with PMD warnings", e);
            }
        }
    }

    private static HighlightSeverity getSeverity(RuleViolation violation) {
        return switch (violation.getRule().getPriority()) {
            case HIGH -> HighlightSeverity.ERROR;
            case MEDIUM_HIGH, MEDIUM -> HighlightSeverity.WARNING;
            case MEDIUM_LOW -> HighlightSeverity.WEAK_WARNING;
            case LOW -> HighlightSeverity.INFORMATION;
        };
    }

    private static ProblemHighlightType getProblemHighlightType(RuleViolation violation) {
        return switch (violation.getRule().getPriority()) {
            case HIGH -> ProblemHighlightType.ERROR;
            case MEDIUM_HIGH, MEDIUM -> ProblemHighlightType.WARNING;
            case MEDIUM_LOW -> ProblemHighlightType.WEAK_WARNING;
            case LOW -> ProblemHighlightType.INFORMATION;
        };
    }
}
