package com.intellij.plugins.bodhi.pmd;

import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.PlatformDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootManager;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileFilter;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.plugins.bodhi.pmd.core.CodeLineCounter;
import com.intellij.plugins.bodhi.pmd.core.PMDProgressRenderer;
import com.intellij.plugins.bodhi.pmd.core.PMDResultCollector;
import com.intellij.plugins.bodhi.pmd.core.RuleSetScoreSpec;
import com.intellij.plugins.bodhi.pmd.tree.PMDRootNode;
import com.intellij.plugins.bodhi.pmd.tree.PMDRuleSetEntryNode;
import com.intellij.plugins.bodhi.pmd.tree.PMDRuleSetNode;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import net.sourceforge.pmd.lang.Language;
import net.sourceforge.pmd.lang.rule.Rule;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.intellij.plugins.bodhi.pmd.filter.VirtualFileFilters.*;

/**
 * Invokes PMD using the PMDResultCollector and gets results from that. This acts as a
 * bridge between the UI and the PMD APIs. It is a singleton.
 *
 * @author bodhi
 * @version 1.0
 */
public class PMDInvoker {
    private static final Log log = LogFactory.getLog(PMDInvoker.class);

    /**
     * The delimiter used for delimiting multiple rules.
     */
    public static final String RULE_DELIMITER = ",";

    // The singleton instance
    private static final PMDInvoker instance = new PMDInvoker();
    private static final VirtualFileFilter SUPPORTED_EXTENSIONS = or(
            fileHasExtension("java"),
            fileHasExtension("kt"));

    /**
     * Prevents instantiation by other classes.
     */
    private PMDInvoker() {
    }

    /**
     * Get the singletone instance.
     *
     * @return the singleton instance
     */
    public static PMDInvoker getInstance() {
        return instance;
    }

    /**
     * Runs PMD based on the given parameters, and populates result.
     *
     * @param actionEvent The action event that triggered run
     * @param ruleSetPaths The ruleSetPath(s) for rules to run
     */
    public void runPMD(AnActionEvent actionEvent, String ruleSetPaths) {
        //If no ruleSetPath is selected, nothing to do
        if (ruleSetPaths == null || ruleSetPaths.isEmpty()) {
            return;
        }
        //Show the tool window
        PMDUtil.getProjectComponent(actionEvent).setupToolWindow();

        Project project = Objects.requireNonNull(actionEvent.getData(PlatformDataKeys.PROJECT));
        PMDProjectComponent projectComponent = project.getService(PMDProjectComponent.class);
        PMDResultPanel resultPanel = projectComponent.getResultPanel();
        PMDRootNode rootNode = resultPanel.getRootNode();

        List<VirtualFile> files = new LinkedList<>();
        if (actionEvent.getPlace().equals(ActionPlaces.PROJECT_VIEW_POPUP)
                || actionEvent.getPlace().equals(ActionPlaces.SCOPE_VIEW_POPUP)
                || actionEvent.getPlace().equals(ActionPlaces.CHANGES_VIEW_POPUP)
                || actionEvent.getPlace().equals(ActionPlaces.MAIN_MENU)
        ) {

            //If selected by right-click on file/folder (s)
            @SuppressWarnings("SwitchStatementWithTooFewBranches")
            VirtualFile[] selectedFiles = switch (actionEvent.getPlace()) {
                case ActionPlaces.MAIN_MENU -> {
                    VirtualFile[] contentRoots = ProjectRootManager.getInstance(project).getContentRoots();
                    yield VfsUtil.getCommonAncestors(contentRoots);
                }
                default -> actionEvent.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY);
            };

            if (selectedFiles == null || selectedFiles.length == 0) {
                //toolWindow.displayErrorMessage("Please select a file to process first");
                rootNode.setFileCount(0);
                return;
            }
            VirtualFileFilter filter = and(SUPPORTED_EXTENSIONS, fileInSources(project));
            if (projectComponent.isSkipTestSources()) {
                filter = and(filter, not(fileInTestSources(project)));
            }
            filter = or(filter, isDirectory());
            for (VirtualFile selectedFile : selectedFiles) {
                //Add all java files recursively
                PMDUtil.listFiles(selectedFile, files, filter, true);
            }
        } else {
            //Run on currently open file in the editor
            VirtualFile[] selectedFiles = FileEditorManager.getInstance(project).getSelectedFiles();
            if (selectedFiles.length == 0) {
                //toolWindow.displayErrorMessage("Please select a file to process first");
                rootNode.setFileCount(0);
                return;
            }
            files.add(selectedFiles[0]);
        }

        //Got the files, start processing now
        processFiles(project, ruleSetPaths, files, projectComponent);
    }

    /**
     * Runs PMD on given files.
     *  @param project the project
     * @param ruleSetPaths The ruleSetPath(s) of rules to run
     * @param files The files on which to run
     * @param projectComponent
     */
    public void processFiles(Project project, final String ruleSetPaths, final List<VirtualFile> files, final PMDProjectComponent projectComponent) {
        ToolWindow toolWindow = ToolWindowManager.getInstance(project).getToolWindow(PMDProjectComponent.TOOL_ID);
        if (toolWindow != null) {
            toolWindow.activate(null);
        }

        //Save all files
        ApplicationManager.getApplication().saveSettings();

        //Run PMD asynchronously
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Running PMD", true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                //Show a progress indicator.
                ProgressIndicator progress = ProgressManager.getInstance().getProgressIndicator();
                progress.setIndeterminate(false);

                String[] ruleSetPathArray = ruleSetPaths.split(RULE_DELIMITER);
                PMDResultPanel resultPanel = projectComponent.getResultPanel();

                System.setProperty("pmd.error_recovery", "true"); //Recover from errors on single files
                PMDRootNode rootNode = resultPanel.getRootNode();
                resultPanel.createProcessingErrorNode();
                rootNode.setFileCount(files.size());
                rootNode.setRuleSetCount(ruleSetPathArray.length);
                rootNode.setRunning(true);

                PMDProgressRenderer progressRenderer = new PMDProgressRenderer(progress, files.size() * ruleSetPathArray.length);
                try {
                    final PsiManager psiManager = PsiManager.getInstance(project);
                    final Map<String, Integer> codeLinesPerLanguages = new HashMap<>();

                    for (String ruleSetPath : ruleSetPathArray) {
                        progress.setText("Running : " + ruleSetPath + " on " + files.size() + " file(s)");

                        //Create a result collector to get results
                        PMDResultCollector collector = new PMDResultCollector();

                        List<PsiFile> psiFiles = ApplicationManager.getApplication().runReadAction(new Computable<>() {
                            @Override
                            public List<PsiFile> compute() {
                                return files.stream()
                                        .map(psiManager::findFile)
                                        .toList();
                            }
                        });
                        //Get the tree nodes from result collector
                        PMDResultCollector.AnalysisResult result = collector.runPMDAndGetResults(
                                psiFiles,
                                ruleSetPath,
                                projectComponent,
                                progressRenderer);
                        // sort rules by priority, rule and suppressed nodes are comparable
                        result.nodes().sort(null);

                        if (addRuleSetNode(resultPanel, ruleSetPath, result, psiFiles, codeLinesPerLanguages, progress)) {
                            rootNode.calculateCounts();
                            resultPanel.reloadResultTree();
                        }
                        if (progress.isCanceled()) {
                            break;
                        }
                    }
                    resultPanel.addProcessingErrorsNodeToRootIfHasAny(); // as last node
                    rootNode.calculateCounts();
                } catch (Throwable t) {
                    rootNode.setRuleSetErrorMsg(t.getMessage());
                    log.error("Error running PMD", t);
                } finally {
                    rootNode.setRunning(false);
                    resultPanel.reloadResultTree();
                    resultPanel.showRootDetails(); // runs after the reload: both are queued on the EDT in order
                }
            }
        });
    }

    /**
     * Adds a node for the rule set when it has findings or a completed analysis with a score definition.
     *
     * @param codeLinesPerLanguages cache of the code line counts within a run, per set of languages (sorted ids)
     * @return whether a node was added
     */
    private static boolean addRuleSetNode(PMDResultPanel resultPanel, String ruleSetPath, PMDResultCollector.AnalysisResult result,
                                          List<PsiFile> psiFiles, Map<String, Integer> codeLinesPerLanguages,
                                          ProgressIndicator progress) {
        String desc = PMDResultCollector.getRuleSetDescription(ruleSetPath);
        Optional<RuleSetScoreSpec> scoreSpec = RuleSetScoreSpec.parse(desc);
        Optional<RuleSetScoreSpec> sustainabilitySpec = RuleSetScoreSpec.parseSustainability(desc);
        boolean showScore = result.complete() && !progress.isCanceled()
                && (scoreSpec.isPresent() || sustainabilitySpec.isPresent());
        if (result.nodes().isEmpty() && !showScore) {
            return false;
        }
        PMDRuleSetNode ruleSetNode = resultPanel.addCreateRuleSetNodeAtRoot(PMDUtil.getBareFileNameFromPath(ruleSetPath));
        ruleSetNode.setToolTip(RuleSetScoreSpec.stripMarker(desc));
        if (showScore) {
            Set<Language> languages = ruleSetLanguages(ruleSetPath);
            String languagesKey = languages.stream().map(Language::getId).sorted().collect(Collectors.joining(","));
            int codeLines = codeLinesPerLanguages.computeIfAbsent(languagesKey,
                    key -> CodeLineCounter.countCodeLines(psiFiles, languages, progress));
            ruleSetNode.setScoreInput(scoreSpec.orElse(null), sustainabilitySpec.orElse(null), codeLines);
        }
        for (PMDRuleSetEntryNode resultRuleNode : result.nodes()) {
            resultPanel.addNode(ruleSetNode, resultRuleNode);
        }
        return true;
    }

    /**
     * @return the PMD languages of the rules in the rule set, empty when the rule set cannot be loaded
     */
    private static Set<Language> ruleSetLanguages(String ruleSetPath) {
        try {
            return PMDResultCollector.getRuleSet(ruleSetPath).getRules().stream()
                    .map(Rule::getLanguage)
                    .collect(Collectors.toSet());
        } catch (PMDResultCollector.InvalidRuleSetException e) {
            return Set.of();
        }
    }

}
