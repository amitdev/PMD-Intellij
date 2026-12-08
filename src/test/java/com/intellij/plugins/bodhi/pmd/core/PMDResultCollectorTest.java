package com.intellij.plugins.bodhi.pmd.core;

import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.document.FileId;
import net.sourceforge.pmd.reporting.Report;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PMDResultCollectorTest {

    /**
     * Scanning a selection without supported source files (e.g. an .iml file) gives no files;
     * the caller sorts the result, so it must be a mutable list.
     */
    @Test
    public void noFilesGivesSortableEmptyResult() {
        PMDResultCollector.AnalysisResult result = new PMDResultCollector().runPMDAndGetResults(List.of(), "rulesets/any.xml", null, null);
        result.nodes().sort(null);
        assertTrue(result.nodes().isEmpty());
        assertFalse(result.complete());
    }

    @Test
    public void zeroViolationsAndNoErrorsAllowsScoring() {
        try (PmdAnalysis pmd = analysisFor("class Example {}")) {
            Report report = pmd.performAnalysisAndCollectReport();
            assertTrue(report.getViolations().isEmpty());
            assertTrue(PMDResultCollector.isAnalysisComplete(pmd, report));
        }
    }

    @Test
    public void zeroViolationsWithAParseErrorWithholdsScoring() {
        try (PmdAnalysis pmd = analysisFor("class Example { void broken( {")) {
            Report report = pmd.performAnalysisAndCollectReport();
            assertTrue(report.getViolations().isEmpty());
            assertFalse(report.getProcessingErrors().isEmpty());
            assertFalse(PMDResultCollector.isAnalysisComplete(pmd, report));
        }
    }

    private static PmdAnalysis analysisFor(String source) {
        PMDConfiguration config = new PMDConfiguration();
        config.addRuleSet("category/java/bestpractices.xml/UnusedPrivateField");
        PmdAnalysis pmd = PmdAnalysis.create(config);
        pmd.files().addSourceFile(FileId.fromPathLikeString("Example.java"), source);
        return pmd;
    }
}
