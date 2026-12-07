/*
 * Copyright (C) 2014 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.drawelements.deqp.runner;

import com.android.compatibility.common.tradefed.build.CompatibilityBuildHelper;
import com.android.compatibility.common.tradefed.targetprep.IncrementalDeqpPreparer;
import com.android.compatibility.common.util.FeatureUtil;
import com.android.ddmlib.IDevice;
import com.android.ddmlib.IShellOutputReceiver;
import com.android.tradefed.build.IFolderBuildInfo;
import com.android.tradefed.config.ConfigurationException;
import com.android.tradefed.config.OptionSetter;
import com.android.tradefed.device.DeviceNotAvailableException;
import com.android.tradefed.device.IManagedTestDevice;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.metrics.proto.MetricMeasurement.Metric;
import com.android.tradefed.result.ITestInvocationListener;
import com.android.tradefed.result.TestDescription;
import com.android.tradefed.result.error.InfraErrorIdentifier;
import com.android.tradefed.testtype.Abi;
import com.android.tradefed.testtype.IAbi;
import com.android.tradefed.testtype.IRemoteTest;
import com.android.tradefed.testtype.IRuntimeHintProvider;
import com.android.tradefed.util.AbiUtils;
import com.android.tradefed.util.FileUtil;
import com.android.tradefed.util.IRunUtil;
import com.android.tradefed.util.RunInterruptedException;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import junit.framework.TestCase;
import org.easymock.EasyMock;
import org.easymock.IAnswer;
import org.easymock.IMocksControl;

/**
 * Unit tests for {@link DeqpTestRunner}.
 */
public class DeqpTestRunnerTest extends TestCase {
    private static final IAbi ABI = new Abi("armeabi-v7a", "32");
    private static final String APP_DIR = "/sdcard/";
    private static final String CASE_LIST_FILE_NAME = "dEQP-TestCaseList.txt";
    private static final String LOG_FILE_NAME = "TestLog.qpa";
    private static final String INSTRUMENTATION_NAME =
        "com.drawelements.deqp/com.drawelements.deqp.testercore.DeqpInstrumentation";
    private static final String QUERY_INSTRUMENTATION_NAME =
        "com.drawelements.deqp/com.drawelements.deqp.platformutil.DeqpPlatformCapabilityQueryInstrumentation";
    private static final String ONLY_LANDSCAPE_FEATURES =
        "feature:" + DeqpTestRunner.FEATURE_LANDSCAPE;
    private static final String ALL_FEATURES =
        ONLY_LANDSCAPE_FEATURES +
        "\nfeature:" + DeqpTestRunner.FEATURE_PORTRAIT;

    private static String ASSUMPTION_FAILURE_MESSAGE = "Assumption Failure";
    private static String PASS_MESSAGE = "Pass";

    private static final TestDescription[] SAMPLE_TEST_IDS = {
        new TestDescription("dEQP-GLES3.missing", "no"),
        new TestDescription("dEQP-GLES3.missing", "nope"),
        new TestDescription("dEQP-GLES3.missing", "donotwant"),
        new TestDescription("dEQP-GLES3.pick_me", "yes"),
        new TestDescription("dEQP-GLES3.pick_me", "ok"),
        new TestDescription("dEQP-GLES3.pick_me", "accepted"),
    };

    private static final TestDescription[] GLES3_INFO_TEST_IDS = {
        new TestDescription("dEQP-GLES3.info", "vendor"),
        new TestDescription("dEQP-GLES3.info", "renderer"),
        new TestDescription("dEQP-GLES3.info", "version"),
        new TestDescription("dEQP-GLES3.info", "shading_language_version"),
        new TestDescription("dEQP-GLES3.info", "extensions"),
        new TestDescription("dEQP-GLES3.info", "render_target"),
    };

    private File mTestsDir = null;
    private ITestDevice mockDevice;
    private IDevice mockIDevice;
    private ITestInvocationListener mockListener;
    private IRunUtil mockRunUtil;

    public static class BuildHelperMock extends CompatibilityBuildHelper {
        private File mTestsDir = null;
        public BuildHelperMock(IFolderBuildInfo buildInfo, File testsDir) {
            super(buildInfo);
            mTestsDir = testsDir;
        }
        @Override
        public File getTestsDir() throws FileNotFoundException {
            return mTestsDir;
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        mTestsDir = FileUtil.createTempDir("deqp-test-cases");
        mockDevice = EasyMock.createMock(ITestDevice.class);
        mockIDevice = EasyMock.createMock(IDevice.class);
        mockListener = EasyMock.createStrictMock(ITestInvocationListener.class);

        // Shared IRunUtil whose sleep() returns instantly, so retry backoffs cost no real time.
        // Interruption tests need a throwing sleep(), so they reset and reconfigure mockRunUtil.
        mockRunUtil = EasyMock.createMock(IRunUtil.class);
        mockRunUtil.sleep(EasyMock.anyLong());
        EasyMock.expectLastCall().anyTimes();
        EasyMock.replay(mockRunUtil);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void tearDown() throws Exception {
        FileUtil.recursiveDelete(mTestsDir);
        super.tearDown();
    }

    private static DeqpTestRunner
    buildGlesTestRunner(int majorVersion, int minorVersion,
        Collection<TestDescription> tests, File testsDir)
        throws ConfigurationException, IOException {
        return buildGlesTestRunner(majorVersion, minorVersion, tests, testsDir, false,
                                   new ArrayList<TestDescription>());
    }

    private static DeqpTestRunner
    buildGlesTestRunner(int majorVersion, int minorVersion, Collection<TestDescription> tests,
                        File testsDir, boolean incrementalDeqpEnabled,
                        Collection<TestDescription> incrementalTests)
        throws ConfigurationException, IOException {

        StringWriter testlist = new StringWriter();
        for (TestDescription test : tests) {
            testlist.write(test.getClassName() + "." + test.getTestName() + "\n");
        }
        StringWriter incrementalTestlist = new StringWriter();
        for (TestDescription test : incrementalTests) {
            incrementalTestlist.write(test.getClassName() + "." + test.getTestName() + "\n");
        }
        return buildGlesTestRunner(majorVersion, minorVersion, testlist.toString(), testsDir,
                                   incrementalDeqpEnabled, incrementalTestlist.toString());
    }

    private static CompatibilityBuildHelper getMockBuildHelper(File testsDir) {
        IFolderBuildInfo mockIFolderBuildInfo =
            EasyMock.createMock(IFolderBuildInfo.class);
        EasyMock.expect(mockIFolderBuildInfo.getBuildAttributes())
            .andReturn(new HashMap<>())
            .anyTimes();
        EasyMock.replay(mockIFolderBuildInfo);
        return new BuildHelperMock(mockIFolderBuildInfo, testsDir);
    }

    private static DeqpTestRunner
    buildGlesTestRunner(int majorVersion, int minorVersion, String testlist, File testsDir,
                        boolean incrementalDeqpEnabled, String incrementalTestlist)
        throws ConfigurationException, IOException {

        DeqpTestRunner runner = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(runner);

        String deqpPackage =
            "dEQP-GLES" + majorVersion +
            (minorVersion > 0 ? Integer.toString(minorVersion) : "");

        final File caselistsFile = new File(testsDir, "gles3-caselist.txt");
        FileUtil.writeToFile(testlist, caselistsFile);

        if (!incrementalTestlist.isEmpty()) {
            final File incrementalCaselistsFile = new File(testsDir,
                "gles3-incremental-caselist.txt");
            FileUtil.writeToFile(incrementalTestlist, incrementalCaselistsFile);
            setter.setOptionValue(
                "incremental-deqp-include-file", incrementalCaselistsFile.getName());
        }

        setter.setOptionValue("deqp-package", deqpPackage);
        setter.setOptionValue("deqp-gl-config-name", "rgba8888d24s8");
        setter.setOptionValue("deqp-caselist-file", caselistsFile.getName());
        setter.setOptionValue("deqp-screen-rotation", "unspecified");
        setter.setOptionValue("deqp-surface-type", "window");
        setter.setOptionValue("enable-incremental-deqp", String.valueOf(incrementalDeqpEnabled));
        runner.setAbi(ABI);
        runner.setBuildHelper(getMockBuildHelper(testsDir));

        return runner;
    }

    private static String getTestId(DeqpTestRunner runner) {
        return AbiUtils.createId(ABI.getName(), runner.getPackageName());
    }

    private static String getCommandLine(String rotation) {
        return String.format(
            "--deqp-caselist-file=%s --deqp-gl-config-name=rgba8888d24s8 "
                + "--deqp-screen-rotation=%s "
                + "--deqp-surface-type=window "
                + "--deqp-log-images=disable "
                + "--deqp-watchdog=enable",
            APP_DIR + CASE_LIST_FILE_NAME, rotation);
    }

    private static String getCommandLine() {
        return getCommandLine("unspecified");
    }

    /**
     * Test version of OpenGL ES.
     */
    private void testGlesVersion(int requiredMajorVersion,
                                 int requiredMinorVersion, int majorVersion,
                                 int minorVersion, String resultCode)
        throws Exception {
        final TestDescription testId = new TestDescription(
            "dEQP-GLES" + Integer.toString(requiredMajorVersion) +
                Integer.toString(requiredMinorVersion) + ".info",
            "version");

        final String testTrie =
            "{dEQP-GLES" + Integer.toString(requiredMajorVersion) +
            Integer.toString(requiredMinorVersion) + "{info{version}}}";

        String resultDetails = resultCode;
        if (resultCode.equals(ASSUMPTION_FAILURE_MESSAGE)) {
            resultDetails =
                DeqpTestRunner.ASSUMPTION_FAILURE_DEQP_LEVEL_LOG_MESSAGE;
        }

        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        final String output = buildTestProcessOutput(tests, resultCode, "Detail" + resultDetails);
        DeqpTestRunner deqpTest = buildGlesTestRunner(
            requiredMajorVersion, requiredMinorVersion, tests, mTestsDir);

        expectGlVersion(majorVersion, minorVersion);

        if (majorVersion > requiredMajorVersion ||
            (majorVersion == requiredMajorVersion &&
             minorVersion >= requiredMinorVersion)) {

            expectAngleSetupAndTeardown();

            expectRenderConfigQuery(requiredMajorVersion,
                                    requiredMinorVersion);

            String commandLine = getCommandLine();

            runInstrumentationLineAndAnswer(testTrie,
                                            commandLine, output);
        }

        expectTestRunStarted(deqpTest, 1);

        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();

        if (resultCode.equals(ASSUMPTION_FAILURE_MESSAGE)) {
            mockListener.testAssumptionFailure(
                EasyMock.eq(testId),
                EasyMock.eq(
                    DeqpTestRunner.ASSUMPTION_FAILURE_DEQP_LEVEL_LOG_MESSAGE));
            EasyMock.expectLastCall().once();
        }

        mockListener.testEnded(EasyMock.eq(testId),
                               EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }



    /**
     * Test that result code produces correctly pass or fail.
     */
    private void testResultCode(final String resultCode, boolean pass)
        throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.info", "version");
        final String testTrie = "{dEQP-GLES3{info{version}}}";


        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        final String output = buildTestProcessOutput(tests, resultCode, "Detail" + resultCode);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        expectGlVersion(3, 0);

        expectRenderConfigQuery(3, 0);

        String commandLine = getCommandLine();

        runInstrumentationLineAndAnswer(testTrie,
                                        commandLine, output);

        expectTestRunStarted(deqpTest, 1);

        expectAngleSetupAndTeardown();

        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();

        if (!pass) {
            mockListener.testFailed(
                testId,
                "=== with config {glformat=rgba8888d24s8,rotation=unspecified,surfacetype=window,required=false} ===\n" +
                    resultCode + ": Detail" + resultCode);

            EasyMock.expectLastCall().once();
        }

        mockListener.testEnded(EasyMock.eq(testId),
                               EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test running multiple test cases.
     */
    public void testRun_multipleTests() throws Exception {
        /* MultiLineReceiver expects "\r\n" line ending. */
        List<TestDescription> tests = Arrays.asList(GLES3_INFO_TEST_IDS);
        final String output = buildTestProcessOutput(tests);

        final String testTrie =
            "{dEQP-GLES3{info{vendor,renderer,version,shading_language_version,extensions,render_target}}}";

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        expectGlVersion(3, 0);

        expectRenderConfigQuery(3, 0);

        String commandLine = getCommandLine();

        runInstrumentationLineAndAnswer(testTrie,
                                        commandLine, output);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    static private String buildTestProcessOutput(Collection<TestDescription> tests) {
        return buildTestProcessOutput(tests, "Pass", "Pass");
    }

    static private String buildTestProcessOutput(Collection<TestDescription> tests, String resultCode, String resultDetails) {
        /* MultiLineReceiver expects "\r\n" line ending. */
        final String outputHeader =
            "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=releaseName\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=2014.x\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=releaseId\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=0xcafebabe\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=targetName\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=android\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=BeginSession\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n";

        final String outputEnd =
            "INSTRUMENTATION_STATUS: dEQP-EventType=EndSession\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_CODE: 0\r\n";

        StringWriter output = new StringWriter();
        output.write(outputHeader);
        for (TestDescription test : tests) {
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-EventType=BeginTestCase\r\n");
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-BeginTestCase-TestCasePath=");
            output.write(test.getClassName());
            output.write(".");
            output.write(test.getTestName());
            output.write("\r\n");
            output.write("INSTRUMENTATION_STATUS_CODE: 0\r\n");
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-TestCaseResult-Code=" + resultCode + "\r\n");
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-TestCaseResult-Details=" + resultDetails + "\r\n");
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-EventType=TestCaseResult\r\n");
            output.write("INSTRUMENTATION_STATUS_CODE: 0\r\n");
            output.write(
                "INSTRUMENTATION_STATUS: dEQP-EventType=EndTestCase\r\n");
            output.write("INSTRUMENTATION_STATUS_CODE: 0\r\n");
        }
        output.write(outputEnd);
        return output.toString();
    }

    /**
     * Builds mock instrumentation process output representing an incomplete or crashed test.
     * <p>
     * Emits a {@code BeginTestCase} event for the specified test case but terminates the session
     * without emitting {@code TestCaseResult} or {@code EndTestCase}. This simulates a process crash
     * while running the test, causing {@code getCurrentTestId()} to remain
     * non-null and marking the test as crashed in the test runner.
     *
     * @param test the test description that starts execution before the process terminates
     * @return raw instrumentation output string
     */
    static private String buildIncompleteTestProcessOutput(TestDescription test) {
        final String outputHeader =
            "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=releaseName\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=2014.x\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=releaseId\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=0xcafebabe\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Name=targetName\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=SessionInfo\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-SessionInfo-Value=android\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_STATUS: dEQP-EventType=BeginSession\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n";

        final String outputEnd =
            "INSTRUMENTATION_STATUS: dEQP-EventType=EndSession\r\n"
            + "INSTRUMENTATION_STATUS_CODE: 0\r\n"
            + "INSTRUMENTATION_CODE: 0\r\n";

        StringWriter output = new StringWriter();
        output.write(outputHeader);
        output.write("INSTRUMENTATION_STATUS: dEQP-EventType=BeginTestCase\r\n");
        output.write("INSTRUMENTATION_STATUS: dEQP-BeginTestCase-TestCasePath=");
        output.write(test.getClassName());
        output.write(".");
        output.write(test.getTestName());
        output.write("\r\n");
        output.write("INSTRUMENTATION_STATUS_CODE: 0\r\n");
        output.write(outputEnd);
        return output.toString();
    }

    private void testFiltering(DeqpTestRunner deqpTest, String expectedTrie,
                               List<TestDescription> expectedTests)
        throws Exception {
        expectGlVersion(3, 0);

        boolean thereAreTests = !expectedTests.isEmpty();

        if (thereAreTests) {
            expectRenderConfigQuery(3, 0);
            String testOut = buildTestProcessOutput(expectedTests);
            runInstrumentationLineAndAnswer(expectedTrie, getCommandLine(), testOut);
        }

        expectRunAndVerifyTest(deqpTest, expectedTests);
    }

    public void testRun_trivialIncludeFilter() throws Exception {
        List<TestDescription> allTests = Arrays.asList(SAMPLE_TEST_IDS);
        List<TestDescription> activeTests = Arrays.asList(
            SAMPLE_TEST_IDS[3], SAMPLE_TEST_IDS[4], SAMPLE_TEST_IDS[5]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes,ok,accepted}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        deqpTest.addIncludeFilter("dEQP-GLES3.pick_me#*");
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testRun_trivialExcludeFilter() throws Exception {
        List<TestDescription> allTests = Arrays.asList(SAMPLE_TEST_IDS);
        List<TestDescription> activeTests = Arrays.asList(
            SAMPLE_TEST_IDS[3], SAMPLE_TEST_IDS[4], SAMPLE_TEST_IDS[5]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes,ok,accepted}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        deqpTest.addExcludeFilter("dEQP-GLES3.missing#*");
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testRun_includeAndExcludeFilter() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.group1", "foo"),
            new TestDescription("dEQP-GLES3.group1", "nope"),
            new TestDescription("dEQP-GLES3.group1", "donotwant"),
            new TestDescription("dEQP-GLES3.group2", "foo"),
            new TestDescription("dEQP-GLES3.group2", "yes"),
            new TestDescription("dEQP-GLES3.group2", "thoushallnotpass"),
        };

        List<TestDescription> allTests = Arrays.asList(testIds);

        List<TestDescription> activeTests = new ArrayList<TestDescription>();
        activeTests.add(testIds[4]);

        String expectedTrie = "{dEQP-GLES3{group2{yes}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);

        Set<String> includes = new HashSet<>();
        includes.add("dEQP-GLES3.group2#*");
        deqpTest.addAllIncludeFilters(includes);

        Set<String> excludes = new HashSet<>();
        excludes.add("*foo");
        excludes.add("*thoushallnotpass");
        deqpTest.addAllExcludeFilters(excludes);
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testRun_includeAll() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.group1", "mememe"),
            new TestDescription("dEQP-GLES3.group1", "yeah"),
            new TestDescription("dEQP-GLES3.group1", "takeitall"),
            new TestDescription("dEQP-GLES3.group2", "jeba"),
            new TestDescription("dEQP-GLES3.group2", "yes"),
            new TestDescription("dEQP-GLES3.group2", "granted"),
        };

        List<TestDescription> allTests = Arrays.asList(testIds);

        String expectedTrie =
            "{dEQP-GLES3{group2{jeba,yes,granted},group1{mememe,yeah,takeitall}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        deqpTest.addIncludeFilter("*");
        testFiltering(deqpTest, expectedTrie, allTests);
    }

    public void testRun_excludeAll() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.group1", "no"),
            new TestDescription("dEQP-GLES3.group1", "nope"),
            new TestDescription("dEQP-GLES3.group1", "nottoday"),
            new TestDescription("dEQP-GLES3.group2", "banned"),
            new TestDescription("dEQP-GLES3.group2", "notrecognized"),
            new TestDescription("dEQP-GLES3.group2", "-2"),
        };

        List<TestDescription> allTests = Arrays.asList(testIds);

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        deqpTest.addExcludeFilter("*");
        expectTestRunStarted(deqpTest, 0);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    public void testRun_incrementalDeqpAttributeSet() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.group1", "no"),
            new TestDescription("dEQP-GLES3.group1", "nope"),
            new TestDescription("dEQP-GLES3.group1", "nottoday"),
            new TestDescription("dEQP-GLES3.group2", "banned"),
            new TestDescription("dEQP-GLES3.group2", "notrecognized"),
            new TestDescription("dEQP-GLES3.group2", "-2"),
        };

        List<TestDescription> allTests = Arrays.asList(testIds);

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);

        HashMap attributes = new HashMap<>();
        attributes.put(IncrementalDeqpPreparer.INCREMENTAL_DEQP_ATTRIBUTE_NAME,
            "");
        IFolderBuildInfo mockBuildInfo =
            EasyMock.createMock(IFolderBuildInfo.class);
        EasyMock.expect(mockBuildInfo.getBuildAttributes())
            .andReturn(attributes)
            .atLeastOnce();
        CompatibilityBuildHelper helper =
            new BuildHelperMock(mockBuildInfo, mTestsDir);
        deqpTest.setBuildHelper(helper);
        EasyMock.replay(mockBuildInfo);

        expectTestRunStarted(deqpTest, 0);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    public void testRun_incrementalDeqpEnabled() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.non-incremental-deqp",
                "should-skip-1"),
            new TestDescription("dEQP-GLES3.non-incremental-deqp",
                "should-skip-2"),
            new TestDescription("dEQP-GLES3.non-incremental-deqp",
                "should-skip-3"),
            new TestDescription("dEQP-GLES3.incremental-deqp", "should-run-1"),
            new TestDescription("dEQP-GLES3.incremental-deqp", "should-run-2"),
            new TestDescription("dEQP-GLES3.incremental-deqp", "should-run-3"),
        };

        List<TestDescription> allTests = new ArrayList<>();
        Collections.addAll(allTests, testIds);

        List<TestDescription> incrementalTests = new ArrayList<>();
        incrementalTests.add(testIds[3]);
        incrementalTests.add(testIds[4]);
        incrementalTests.add(testIds[5]);

        final String output = buildTestProcessOutput(incrementalTests);
        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir, true, incrementalTests);

        String testTrie =
            "{dEQP-GLES3{incremental-deqp{should-run-1,should-run-2,should-run-3}}}";

        expectGlVersion(3, 0);

        expectRenderConfigQuery(3, 0);

        String commandLine = getCommandLine();

        runInstrumentationLineAndAnswer(testTrie,
            commandLine, output);

        expectRunAndVerifyTest(deqpTest, incrementalTests);
    }

    /**
     * Test running a unexecutable test.
     */
    public void testRun_unexecutableTests() throws Exception {
        final String instrumentationAnswerNoExecs = buildTestProcessOutput(Collections.emptyList());

        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.missing", "no"),
            new TestDescription("dEQP-GLES3.missing", "nope"),
            new TestDescription("dEQP-GLES3.missing", "donotwant"),
        };

        final String[] testPaths = {
            "dEQP-GLES3.missing.no",
            "dEQP-GLES3.missing.nope",
            "dEQP-GLES3.missing.donotwant",
        };


        List<TestDescription> tests = Arrays.asList(testIds);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        expectGlVersion(3, 0);

        expectRenderConfigQuery(3, 0);

        String commandLine = getCommandLine();

        // first try
        runInstrumentationLineAndAnswer(
            "{dEQP-GLES3{missing{no,nope,donotwant}}}",
            commandLine, instrumentationAnswerNoExecs);

        // splitting begins
        runInstrumentationLineAndAnswer(
            "{dEQP-GLES3{missing{no}}}", commandLine,
            instrumentationAnswerNoExecs);
        runInstrumentationLineAndAnswer(
            "{dEQP-GLES3{missing{nope,donotwant}}}",
            commandLine, instrumentationAnswerNoExecs);
        runInstrumentationLineAndAnswer(
            "{dEQP-GLES3{missing{nope}}}", commandLine,
            instrumentationAnswerNoExecs);
        runInstrumentationLineAndAnswer(
            "{dEQP-GLES3{missing{donotwant}}}",
            commandLine, instrumentationAnswerNoExecs);

        expectTestRunStarted(deqpTest, testPaths.length);

        expectAngleSetupAndTeardown();

        for (int i = 0; i < testPaths.length; i++) {
            mockListener.testStarted(EasyMock.eq(testIds[i]));
            EasyMock.expectLastCall().once();

            mockListener.testFailed(
                EasyMock.eq(testIds[i]),
                EasyMock.eq(
                    "=== with config {glformat=rgba8888d24s8,rotation=unspecified,surfacetype=window,required=false} ===\n"
                    + "Abort: Test cannot be executed"));
            EasyMock.expectLastCall().once();

            mockListener.testEnded(EasyMock.eq(testIds[i]),
                                   EasyMock.<HashMap<String, Metric>>notNull());
            EasyMock.expectLastCall().once();
        }

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that test are left unexecuted if pm list query fails
     */
    public void testRun_queryPmListFailure() throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.orientation", "test");

        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        // Note: If the rotation is the default unspecified, features are not
        // queried at all
        setter.setOptionValue("deqp-screen-rotation", "90");

        expectGlVersion(3, 0);

        EasyMock.expect(mockDevice.executeShellCommand("pm list features"))
            .andReturn("not a valid format");

        expectTestRunStarted(deqpTest, 1);
        expectAngleSetup();

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that test are left unexecuted if renderablity query fails
     */
    public void testRun_queryRenderabilityFailure() throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.orientation", "test");


        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        expectGlVersion(3, 0);

        expectRenderConfigQueryAndReturn(
            "--deqp-gl-config-name=rgba8888d24s8 "
                + "--deqp-screen-rotation=unspecified "
                + "--deqp-surface-type=window "
                + "--deqp-gl-major-version=3 "
                + "--deqp-gl-minor-version=0",
            "Maybe?");

        expectTestRunStarted(deqpTest, 1);

        expectAngleSetup();
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that orientation is supplied to runner correctly
     */
    private void testOrientation(final String rotation,
                                 final String featureString) throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.orientation", "test");
        final String testTrie = "{dEQP-GLES3{orientation{test}}}";


        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        final String output = buildTestProcessOutput(tests);
        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-screen-rotation", rotation);

        expectGlVersion(3, 0);

        if (!rotation.equals(BatchRunConfiguration.ROTATION_UNSPECIFIED)) {
            EasyMock.expect(mockDevice.executeShellCommand("pm list features"))
                .andReturn(featureString);
        }

        final boolean isPortraitOrientation =
            rotation.equals(BatchRunConfiguration.ROTATION_PORTRAIT) ||
            rotation.equals(BatchRunConfiguration.ROTATION_REVERSE_PORTRAIT);
        final boolean isLandscapeOrientation =
            rotation.equals(BatchRunConfiguration.ROTATION_LANDSCAPE) ||
            rotation.equals(BatchRunConfiguration.ROTATION_REVERSE_LANDSCAPE);
        final boolean executable =
            rotation.equals(BatchRunConfiguration.ROTATION_UNSPECIFIED) ||
            (isPortraitOrientation &&
             featureString.contains(DeqpTestRunner.FEATURE_PORTRAIT)) ||
            (isLandscapeOrientation &&
             featureString.contains(DeqpTestRunner.FEATURE_LANDSCAPE));

        if (executable) {
            expectRenderConfigQuery(
                String.format(
                    "--deqp-gl-config-name=rgba8888d24s8 --deqp-screen-rotation=%s "
                        +
                        "--deqp-surface-type=window --deqp-gl-major-version=3 "
                        + "--deqp-gl-minor-version=0",
                    rotation));

            String commandLine = getCommandLine(rotation);

            runInstrumentationLineAndAnswer(testTrie,
                                            commandLine, output);
        }

        expectRunAndVerifyTest(deqpTest, Collections.singletonList(testId));
    }

    /**
     * Test OpeGL ES3 tests on device with OpenGL ES2.
     */
    public void testRun_require30DeviceVersion20() throws Exception {
        testGlesVersion(3, 0, 2, 0, ASSUMPTION_FAILURE_MESSAGE);
    }

    /**
     * Test OpeGL ES3.1 tests on device with OpenGL ES2.
     */
    public void testRun_require31DeviceVersion20() throws Exception {
        testGlesVersion(3, 1, 2, 0, ASSUMPTION_FAILURE_MESSAGE);
    }

    /**
     * Test OpeGL ES3 tests on device with OpenGL ES3.
     */
    public void testRun_require30DeviceVersion30() throws Exception {
        testGlesVersion(3, 0, 3, 0, PASS_MESSAGE);
    }

    /**
     * Test OpeGL ES3.1 tests on device with OpenGL ES3.
     */
    public void testRun_require31DeviceVersion30() throws Exception {
        testGlesVersion(3, 1, 3, 0, ASSUMPTION_FAILURE_MESSAGE);
    }

    /**
     * Test OpeGL ES3 tests on device with OpenGL ES3.1.
     */
    public void testRun_require30DeviceVersion31() throws Exception {
        testGlesVersion(3, 0, 3, 1, PASS_MESSAGE);
    }

    /**
     * Test OpeGL ES3.1 tests on device with OpenGL ES3.1.
     */
    public void testRun_require31DeviceVersion31() throws Exception {
        testGlesVersion(3, 1, 3, 1, PASS_MESSAGE);
    }

    /**
     * Test dEQP Pass result code.
     */
    public void testRun_resultPass() throws Exception {
        testResultCode("Pass", true);
    }

    /**
     * Test dEQP Fail result code.
     */
    public void testRun_resultFail() throws Exception {
        testResultCode("Fail", false);
    }

    /**
     * Test dEQP NotSupported result code.
     */
    public void testRun_resultNotSupported() throws Exception {
        testResultCode("NotSupported", true);
    }

    /**
     * Test dEQP QualityWarning result code.
     */
    public void testRun_resultQualityWarning() throws Exception {
        testResultCode("QualityWarning", true);
    }

    /**
     * Test dEQP CompatibilityWarning result code.
     */
    public void testRun_resultCompatibilityWarning() throws Exception {
        testResultCode("CompatibilityWarning", true);
    }

    /**
     * Test dEQP ResourceError result code.
     */
    public void testRun_resultResourceError() throws Exception {
        testResultCode("ResourceError", false);
    }

    /**
     * Test dEQP InternalError result code.
     */
    public void testRun_resultInternalError() throws Exception {
        testResultCode("InternalError", false);
    }

    /**
     * Test dEQP Crash result code.
     */
    public void testRun_resultCrash() throws Exception {
        testResultCode("Crash", false);
    }

    /**
     * Test dEQP Timeout result code.
     */
    public void testRun_resultTimeout() throws Exception {
        testResultCode("Timeout", false);
    }
    /**
     * Test dEQP Orientation
     */
    public void testRun_orientationLandscape() throws Exception {
        testOrientation("90", ALL_FEATURES);
    }

    /**
     * Test dEQP Orientation
     */
    public void testRun_orientationPortrait() throws Exception {
        testOrientation("0", ALL_FEATURES);
    }

    /**
     * Test dEQP Orientation
     */
    public void testRun_orientationReverseLandscape() throws Exception {
        testOrientation("270", ALL_FEATURES);
    }

    /**
     * Test dEQP Orientation
     */
    public void testRun_orientationReversePortrait() throws Exception {
        testOrientation("180", ALL_FEATURES);
    }

    /**
     * Test dEQP Orientation
     */
    public void testRun_orientationUnspecified() throws Exception {
        testOrientation("unspecified", ALL_FEATURES);
    }

    /**
     * Test dEQP Orientation with limited features
     */
    public void testRun_orientationUnspecifiedLimitedFeatures()
        throws Exception {
        testOrientation("unspecified", ONLY_LANDSCAPE_FEATURES);
    }

    /**
     * Test dEQP Orientation with limited features
     */
    public void testRun_orientationLandscapeLimitedFeatures() throws Exception {
        testOrientation("90", ONLY_LANDSCAPE_FEATURES);
    }

    /**
     * Test dEQP Orientation with limited features
     */
    public void testRun_orientationPortraitLimitedFeatures() throws Exception {
        testOrientation("0", ONLY_LANDSCAPE_FEATURES);
    }

    /**
     * Test dEQP unsupported pixel format
     */
    public void testRun_unsupportedPixelFormat() throws Exception {
        final String pixelFormat = "rgba5658d16m4";
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.pixelformat", "test");


        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-gl-config-name", pixelFormat);

        expectGlVersion(3, 0);

        expectRenderConfigQueryAndReturn(
            String.format(
                "--deqp-gl-config-name=%s --deqp-screen-rotation=unspecified "
                    + "--deqp-surface-type=window "
                    + "--deqp-gl-major-version=3 "
                    + "--deqp-gl-minor-version=0",
                pixelFormat),
            "No");

        expectRunAndVerifyTest(deqpTest, Collections.singletonList(testId));
    }

    /**
     * Test interface to mock Tradefed device types.
     */
    public static interface RecoverableTestDevice
        extends ITestDevice, IManagedTestDevice {}

    private static enum RecoveryEvent {
        PROGRESS,
        FAIL_CONNECTION_REFUSED,
        FAIL_LINK_KILLED,
    }

    private void runRecoveryWithPattern(DeqpTestRunner.Recovery recovery,
                                        RecoveryEvent[] events)
        throws DeviceNotAvailableException {
        for (RecoveryEvent event : events) {
            switch (event) {
            case PROGRESS:
                recovery.onExecutionProgressed();
                break;
            case FAIL_CONNECTION_REFUSED:
                recovery.recoverConnectionRefused();
                break;
            case FAIL_LINK_KILLED:
                recovery.recoverComLinkKilled();
                break;
            }
        }
    }

    private void setRecoveryExpectationWait(
        DeqpTestRunner.ISleepProvider mockSleepProvider) {
        mockSleepProvider.sleep(EasyMock.gt(0));
        EasyMock.expectLastCall().once();
    }

    private void setRecoveryExpectationKillProcess(
        DeqpTestRunner.ISleepProvider mockSleepProvider)
        throws DeviceNotAvailableException {
        expectShellCommandContains("ps", "root 1234 com.drawelement.deqp");
        expectShellCommand("kill -9 1234", "");

        // Recovery checks if kill failed
        mockSleepProvider.sleep(EasyMock.gt(0));
        EasyMock.expectLastCall().once();
        expectShellCommandContains("ps", "");
    }

    private void
    setRecoveryExpectationRecovery()
        throws DeviceNotAvailableException {
        EasyMock.expect(((RecoverableTestDevice) mockDevice).recoverDevice()).andReturn(true).once();
    }

    private void setRecoveryExpectationReboot()
        throws DeviceNotAvailableException {
        mockDevice.reboot();
        EasyMock.expectLastCall().once();
    }

    private int setRecoveryExpectationOfAConnFailure(
        DeqpTestRunner.ISleepProvider mockSleepProvider,
        int numConsecutiveErrors) throws DeviceNotAvailableException {
        switch (numConsecutiveErrors) {
        case 0:
        case 1:
            setRecoveryExpectationRecovery();
            return 2;
        case 2:
            setRecoveryExpectationReboot();
            return 3;
        default:
            return 4;
        }
    }

    private int setRecoveryExpectationOfAComKilled(
        DeqpTestRunner.ISleepProvider mockSleepProvider,
        int numConsecutiveErrors) throws DeviceNotAvailableException {
        switch (numConsecutiveErrors) {
        case 0:
            setRecoveryExpectationWait(mockSleepProvider);
            setRecoveryExpectationKillProcess(mockSleepProvider);
            return 1;
        case 1:
            setRecoveryExpectationRecovery();
            setRecoveryExpectationKillProcess(mockSleepProvider);
            return 2;
        case 2:
            setRecoveryExpectationReboot();
            return 3;
        default:
            return 4;
        }
    }

    private void setRecoveryExpectationsOfAPattern(
        DeqpTestRunner.ISleepProvider mockSleepProvider, RecoveryEvent[] events)
        throws DeviceNotAvailableException {
        int numConsecutiveErrors = 0;
        for (RecoveryEvent event : events) {
            switch (event) {
            case PROGRESS:
                numConsecutiveErrors = 0;
                break;
            case FAIL_CONNECTION_REFUSED:
                numConsecutiveErrors = setRecoveryExpectationOfAConnFailure(
                    mockSleepProvider, numConsecutiveErrors);
                break;
            case FAIL_LINK_KILLED:
                numConsecutiveErrors = setRecoveryExpectationOfAComKilled(
                    mockSleepProvider, numConsecutiveErrors);
                break;
            }
        }
    }

    /**
     * Test dEQP runner recovery state machine.
     */
    private void testRecoveryWithPattern(boolean expectSuccess,
                                         RecoveryEvent... pattern)
        throws Exception {
        DeqpTestRunner.Recovery recovery = new DeqpTestRunner.Recovery();
        IMocksControl orderedControl = EasyMock.createStrictControl();
        mockDevice = orderedControl.createMock(RecoverableTestDevice.class);
        EasyMock.expect(mockDevice.getSerialNumber()).andStubReturn("SERIAL");
        DeqpTestRunner.ISleepProvider mockSleepProvider =
            orderedControl.createMock(DeqpTestRunner.ISleepProvider.class);

        setRecoveryExpectationsOfAPattern(mockSleepProvider,
                                          pattern);

        orderedControl.replay();

        recovery.setDevice(mockDevice);
        recovery.setSleepProvider(mockSleepProvider);
        try {
            runRecoveryWithPattern(recovery, pattern);
            if (!expectSuccess) {
                fail("Expected DeviceNotAvailableException");
            }
        } catch (DeviceNotAvailableException ex) {
            if (expectSuccess) {
                fail("Did not expect DeviceNotAvailableException");
            }
        }

        orderedControl.verify();
    }

    // basic patterns

    public void testRecovery_NoEvents() throws Exception {
        testRecoveryWithPattern(true);
    }

    public void testRecovery_AllOk() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.PROGRESS,
                                RecoveryEvent.PROGRESS);
    }

    // conn fail patterns

    public void testRecovery_OneConnectionFailureBegin() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_TwoConnectionFailuresBegin() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_ThreeConnectionFailuresBegin() throws Exception {
        testRecoveryWithPattern(false, RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED);
    }

    public void testRecovery_OneConnectionFailureMid() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.PROGRESS,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_TwoConnectionFailuresMid() throws Exception {
        testRecoveryWithPattern(
            true, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_CONNECTION_REFUSED,
            RecoveryEvent.FAIL_CONNECTION_REFUSED, RecoveryEvent.PROGRESS);
    }

    public void testRecovery_ThreeConnectionFailuresMid() throws Exception {
        testRecoveryWithPattern(false, RecoveryEvent.PROGRESS,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED,
                                RecoveryEvent.FAIL_CONNECTION_REFUSED);
    }

    // link fail patterns

    public void testRecovery_OneLinkFailureBegin() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_TwoLinkFailuresBegin() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_ThreeLinkFailuresBegin() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_FourLinkFailuresBegin() throws Exception {
        testRecoveryWithPattern(false, RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.FAIL_LINK_KILLED);
    }

    public void testRecovery_OneLinkFailureMid() throws Exception {
        testRecoveryWithPattern(true, RecoveryEvent.PROGRESS,
                                RecoveryEvent.FAIL_LINK_KILLED,
                                RecoveryEvent.PROGRESS);
    }

    public void testRecovery_TwoLinkFailuresMid() throws Exception {
        testRecoveryWithPattern(
            true, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.FAIL_LINK_KILLED, RecoveryEvent.PROGRESS);
    }

    public void testRecovery_ThreeLinkFailuresMid() throws Exception {
        testRecoveryWithPattern(
            true, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.FAIL_LINK_KILLED, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.PROGRESS);
    }

    public void testRecovery_FourLinkFailuresMid() throws Exception {
        testRecoveryWithPattern(
            false, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.FAIL_LINK_KILLED, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.FAIL_LINK_KILLED);
    }

    // mixed patterns

    public void testRecovery_MixedFailuresProgressBetween() throws Exception {
        testRecoveryWithPattern(
            true, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_CONNECTION_REFUSED,
            RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_CONNECTION_REFUSED,
            RecoveryEvent.PROGRESS);
    }

    public void testRecovery_MixedFailuresNoProgressBetween() throws Exception {
        testRecoveryWithPattern(
            true, RecoveryEvent.PROGRESS, RecoveryEvent.FAIL_LINK_KILLED,
            RecoveryEvent.FAIL_CONNECTION_REFUSED,
            RecoveryEvent.FAIL_LINK_KILLED, RecoveryEvent.PROGRESS);
    }

    /**
     * Test recovery if process cannot be killed
     */
    public void testRecovery_unkillableProcess() throws Exception {
        DeqpTestRunner.Recovery recovery = new DeqpTestRunner.Recovery();
        IMocksControl orderedControl = EasyMock.createStrictControl();
        mockDevice = orderedControl.createMock(RecoverableTestDevice.class);
        DeqpTestRunner.ISleepProvider mockSleepProvider =
            orderedControl.createMock(DeqpTestRunner.ISleepProvider.class);

        // recovery attempts to kill the process after a timeout
        mockSleepProvider.sleep(EasyMock.gt(0));
        expectShellCommandContains("ps", "root 1234 com.drawelement.deqp");
        expectShellCommand("kill -9 1234", "");

        // Recovery checks if kill failed
        mockSleepProvider.sleep(EasyMock.gt(0));
        EasyMock.expectLastCall().once();
        expectShellCommandContains("ps", "root 1234 com.drawelement.deqp");

        // Recovery resets the connection
        EasyMock.expect(((RecoverableTestDevice) mockDevice).recoverDevice()).andReturn(true);

        // and attempts to kill the process again
        expectShellCommandContains("ps", "root 1234 com.drawelement.deqp");
        expectShellCommand("kill -9 1234", "");

        // Recovery checks if kill failed
        mockSleepProvider.sleep(EasyMock.gt(0));
        EasyMock.expectLastCall().once();
        expectShellCommandContains("ps", "root 1234 com.drawelement.deqp");

        // recovery reboots the device
        mockDevice.reboot();
        EasyMock.expectLastCall().once();

        orderedControl.replay();
        recovery.setDevice(mockDevice);
        recovery.setSleepProvider(mockSleepProvider);
        recovery.recoverComLinkKilled();
        orderedControl.verify();
    }

    /**
     * Test external interruption before batch run.
     */
    public void testInterrupt_killBeforeBatch() throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.interrupt", "test");

        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        EasyMock.reset(mockRunUtil);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        deqpTest.setDevice(mockDevice);
        deqpTest.setRunUtil(mockRunUtil);

        expectGlVersion(3, 0);

        expectRenderConfigQuery(
            "--deqp-gl-config-name=rgba8888d24s8 --deqp-screen-rotation=unspecified "
                + "--deqp-surface-type=window --deqp-gl-major-version=3 "
                + "--deqp-gl-minor-version=0");

        mockRunUtil.sleep(0);
        EasyMock.expectLastCall().andThrow(new RunInterruptedException(
            "message", InfraErrorIdentifier.TRADEFED_SHUTTING_DOWN));

        expectTestRunStarted(deqpTest, 1);
        expectAngleSetup();
        expectTestRunEnded();

        EasyMock.replay(mockRunUtil);
        runAndVerifyTestThrowsException(deqpTest, RunInterruptedException.class);
        EasyMock.verify(mockRunUtil);
    }

    private void
    runShardedTest(TestDescription[] testIds,
                   ArrayList<ArrayList<TestDescription>> testsForShard)
        throws Exception {
        List<TestDescription> tests = Arrays.asList(testIds);
        DeqpTestRunner runner = buildGlesTestRunner(3, 0, tests, mTestsDir);
        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>)runner.split();

        for (int shardIndex = 0; shardIndex < shards.size(); shardIndex++) {
            EasyMock.reset(mockDevice, mockIDevice, mockListener);
            DeqpTestRunner shard = (DeqpTestRunner)shards.get(shardIndex);
            shard.setBuildHelper(getMockBuildHelper(mTestsDir));

            ArrayList<TestDescription> shardTests =
                testsForShard.get(shardIndex);

            expectGlVersion(3, 0);
            expectRenderConfigQuery(3, 0);

            String testOut = buildTestProcessOutput(shardTests);
            // NOTE: This assumes that there won't be multiple batches per
            // shard!
            runInstrumentationLineAndAnswer(shardTests, testOut);

            expectRunAndVerifyTest(shard, shardTests);
        }
    }

    public void testSharding_smallTrivial() throws Exception {
        ArrayList<ArrayList<TestDescription>> shardedTests = new ArrayList<>();
        ArrayList<TestDescription> shardOne = new ArrayList<>(Arrays.asList(GLES3_INFO_TEST_IDS));
        shardedTests.add(shardOne);
        runShardedTest(GLES3_INFO_TEST_IDS, shardedTests);
    }

    public void testSharding_twoShards() throws Exception {
        final int TEST_COUNT = 1237;
        final int SHARD_SIZE = 1000;

        ArrayList<TestDescription> testIds = new ArrayList<>(TEST_COUNT);
        for (int i = 0; i < TEST_COUNT; i++) {
            testIds.add(new TestDescription("dEQP-GLES3.funny.group",
                                            String.valueOf(i)));
        }

        ArrayList<ArrayList<TestDescription>> shardedTests = new ArrayList<>();
        ArrayList<TestDescription> shard = new ArrayList<>();
        for (int i = 0; i < testIds.size(); i++) {
            if (i == SHARD_SIZE) {
                shardedTests.add(shard);
                shard = new ArrayList<>();
            }
            shard.add(testIds.get(i));
        }
        shardedTests.add(shard);
        runShardedTest(testIds.toArray(new TestDescription[testIds.size()]),
                       shardedTests);
    }

    public void testSharding_empty() throws Exception {
        DeqpTestRunner runner = buildGlesTestRunner(
            3, 0, new ArrayList<TestDescription>(), mTestsDir);
        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>)runner.split();
        // Returns empty list when there are no tests to run to omit empty caselists.
        assertNotNull(shards);
        assertTrue(shards.isEmpty());
    }

    /**
     * Test external interruption in testFailed().
     */
    public void testInterrupt_killReportTestFailed() throws Exception {
        final TestDescription testId =
            new TestDescription("dEQP-GLES3.interrupt", "test");
        final String testTrie = "{dEQP-GLES3{interrupt{test}}}";

        Collection<TestDescription> tests = new ArrayList<TestDescription>();
        tests.add(testId);

        final String output = buildTestProcessOutput(tests, "Fail", "Fail");

        EasyMock.reset(mockRunUtil);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        deqpTest.setDevice(mockDevice);
        deqpTest.setRunUtil(mockRunUtil);

        expectGlVersion(3, 0);

        expectRenderConfigQuery(
            "--deqp-gl-config-name=rgba8888d24s8 --deqp-screen-rotation=unspecified "
                + "--deqp-surface-type=window --deqp-gl-major-version=3 "
                + "--deqp-gl-minor-version=0");

        mockRunUtil.sleep(0);
        EasyMock.expectLastCall().once();

        String commandLine = getCommandLine();

        runInstrumentationLineAndAnswer(testTrie,
                                        commandLine, output);

        expectTestRunStarted(deqpTest, 1);

        expectAngleSetup();

        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();

        mockListener.testFailed(EasyMock.eq(testId),
                                EasyMock.<String>notNull());
        EasyMock.expectLastCall().andThrow(new RunInterruptedException(
            "message", InfraErrorIdentifier.TRADEFED_SHUTTING_DOWN));

        expectTestRunEnded();

        EasyMock.replay(mockRunUtil);
        runAndVerifyTestThrowsException(deqpTest, RunInterruptedException.class);
        EasyMock.verify(mockRunUtil);
    }

    public void testRuntimeHint_optionSet() throws Exception {
        final String testTrie =
            "{dEQP-GLES3{info{vendor,renderer,version,shading_language_version,extensions,render_target}}}";

        List<TestDescription> tests = Arrays.asList(GLES3_INFO_TEST_IDS);

        final String output = buildTestProcessOutput(tests);
        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        final long runtimeMs = 123456;
        setter.setOptionValue("runtime-hint", String.valueOf(runtimeMs));
        assertEquals("Wrong expected runtime - option not passed cleanly",
                     runtimeMs, deqpTest.getRuntimeHint());

        // Try running the tests as well. The unit tests do not set the hint be
        // default, so that case is covered.

        expectGlVersion(3, 0);

        expectRenderConfigQuery(3, 0);

        String commandLine = getCommandLine();

        runInstrumentationLineAndAnswer(testTrie,
                                        commandLine, output);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    public void testRuntimeHint_optionSetSharded() throws Exception {
        final int TEST_COUNT = 1237;
        final int SHARD_SIZE = 1000;

        ArrayList<TestDescription> testIds = new ArrayList<>(TEST_COUNT);
        for (int i = 0; i < TEST_COUNT; i++) {
            testIds.add(new TestDescription("dEQP-GLES3.funny.group",
                                            String.valueOf(i)));
        }

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, testIds, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        final long fullRuntimeMs = testIds.size() * 100;
        setter.setOptionValue("runtime-hint", String.valueOf(fullRuntimeMs));

        ArrayList<IRemoteTest> shards =
            (ArrayList<IRemoteTest>)deqpTest.split();
        assertEquals("First shard's time not proportional to test count",
                     (fullRuntimeMs * SHARD_SIZE) / TEST_COUNT,
                     ((IRuntimeHintProvider)shards.get(0)).getRuntimeHint());
        assertEquals("Second shard's time not proportional to test count",
                     (fullRuntimeMs * (TEST_COUNT - SHARD_SIZE)) / TEST_COUNT,
                     ((IRuntimeHintProvider)shards.get(1)).getRuntimeHint());
    }

    public void testRuntimeHint_optionNotSet() throws Exception {
        List<TestDescription> tests = Arrays.asList(GLES3_INFO_TEST_IDS);

        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        long runtime = deqpTest.getRuntimeHint();
        assertTrue("Runtime for tests must be positive", runtime > 0);
        assertTrue("Runtime for tests must be reasonable",
                   runtime < (1000 * 10)); // Must be done in 10s
    }

    private void runInstrumentationLineAndAnswer(final Collection<TestDescription> tests,
                                                 final String output)
        throws Exception {
        String cmd = getCommandLine();
        String expectedTrie = DeqpTestRunner.generateTestCaseTrie(tests);
        runInstrumentationLineAndAnswer(expectedTrie, cmd, output);
    }



    private void
    runInstrumentationLineAndAnswer(final String testTrie, final String cmd,
                                    final String output) throws Exception {
        expectRemoveFile(APP_DIR + CASE_LIST_FILE_NAME);
        expectRemoveFile(APP_DIR + LOG_FILE_NAME);

        String remotePath = APP_DIR + CASE_LIST_FILE_NAME;
        expectPushString(EasyMock.eq(testTrie + "\n"), EasyMock.eq(remotePath));

        String logFilename = APP_DIR + LOG_FILE_NAME;
        expectInstrumentationCommand(logFilename, cmd, output);
    }

    private void
    runInstrumentationLineAndAnswerParallel(final List<TestDescription> tests,
                                            final String output, int expectedParallelBatches, int maxWorkers) throws Exception {
        expectRemoveFolder(DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS);
        expectRemoveFolder(DeqpTestRunner.APP_DIR_PARALLEL_LOGS);
        expectCreateDirectory(DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS);
        expectCreateDirectory(DeqpTestRunner.APP_DIR_PARALLEL_LOGS);

        final int batchSize = 1000;
        for (int i = 0; i < expectedParallelBatches; i++) {
            String remotePath = DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS + "dEQP-part" + (i + 1) + ".txt";
            List<TestDescription> subList = tests.subList(i * batchSize, Math.min((i + 1) * batchSize, tests.size()));
            String expectedTrie = DeqpTestRunner.generateTestCaseTrie(subList);
            expectPushString(EasyMock.eq(expectedTrie + "\n"),
                             EasyMock.eq(remotePath));
        }

        String logFilename = DeqpTestRunner.APP_DIR_PARALLEL_LOGS;
        String parallelCmd =
            "--deqp-gl-config-name=rgba8888d24s8 --deqp-screen-rotation=unspecified "
            + "--deqp-surface-type=window --deqp-log-images=disable --deqp-log-shader-sources=disable "
            + "--deqp-watchdog=enable";
        expectInstrumentationCommand(logFilename, parallelCmd, output, true, maxWorkers);
    }


    static private void writeStringsToFile(File target, Set<String> strings)
        throws IOException {
        try (PrintWriter out = new PrintWriter(new FileWriter(target))) {
            out.print(String.join(System.lineSeparator(), strings));
            out.println();
        }
    }

    private void addFilterFileForOption(DeqpTestRunner test,
                                        Set<String> filters, String option)
        throws IOException, ConfigurationException {
        String filterFile = option + ".txt";
        writeStringsToFile(new File(mTestsDir, filterFile), filters);
        OptionSetter setter = new OptionSetter(test);
        setter.setOptionValue(option, filterFile);
    }

    public void testIncludeFilterFile() throws Exception {
        List<TestDescription> allTests = Arrays.asList(SAMPLE_TEST_IDS);
        List<TestDescription> activeTests = Arrays.asList(
            SAMPLE_TEST_IDS[3], SAMPLE_TEST_IDS[4], SAMPLE_TEST_IDS[5]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes,ok,accepted}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        Set<String> includes = new HashSet<>();
        includes.add("dEQP-GLES3.pick_me#*");
        addFilterFileForOption(deqpTest, includes, "include-filter-file");
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testMissingIncludeFilterFile() throws Exception {
        List<TestDescription> allTests = Arrays.asList(
            SAMPLE_TEST_IDS[3], SAMPLE_TEST_IDS[4], SAMPLE_TEST_IDS[5]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes,ok,accepted}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("include-filter-file", "not-a-file.txt");
        try {
            testFiltering(deqpTest, expectedTrie, allTests);
            fail("Test execution should have aborted with exception.");
        } catch (RuntimeException e) {
        }
    }

    public void testExcludeFilterFile() throws Exception {
        List<TestDescription> allTests = Arrays.asList(SAMPLE_TEST_IDS);
        List<TestDescription> activeTests = Arrays.asList(
            SAMPLE_TEST_IDS[3], SAMPLE_TEST_IDS[4], SAMPLE_TEST_IDS[5]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes,ok,accepted}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        Set<String> excludes = new HashSet<>();
        excludes.add("dEQP-GLES3.missing#*");
        addFilterFileForOption(deqpTest, excludes, "exclude-filter-file");
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testFilterComboWithFiles() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.group1", "footah"),
            new TestDescription("dEQP-GLES3.group1", "foo"),
            new TestDescription("dEQP-GLES3.group1", "nope"),
            new TestDescription("dEQP-GLES3.group1", "nonotwant"),
            new TestDescription("dEQP-GLES3.group2", "foo"),
            new TestDescription("dEQP-GLES3.group2", "yes"),
            new TestDescription("dEQP-GLES3.group2", "thoushallnotpass"),
        };

        List<TestDescription> allTests = Arrays.asList(testIds);

        List<TestDescription> activeTests = new ArrayList<TestDescription>();
        activeTests.add(testIds[0]);
        activeTests.add(testIds[5]);

        String expectedTrie = "{dEQP-GLES3{group2{yes},group1{footah}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);

        Set<String> includes = new HashSet<>();
        includes.add("dEQP-GLES3.group2#*");
        deqpTest.addAllIncludeFilters(includes);

        Set<String> fileIncludes = new HashSet<>();
        fileIncludes.add("dEQP-GLES3.group1#no*");
        fileIncludes.add("dEQP-GLES3.group1#foo*");
        addFilterFileForOption(deqpTest, fileIncludes, "include-filter-file");

        Set<String> fileExcludes = new HashSet<>();
        fileExcludes.add("*foo");
        fileExcludes.add("*thoushallnotpass");
        addFilterFileForOption(deqpTest, fileExcludes, "exclude-filter-file");

        deqpTest.addExcludeFilter("dEQP-GLES3.group1#no*");

        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    public void testDotToHashConversionInFilters() throws Exception {
        final TestDescription[] testIds = {
            new TestDescription("dEQP-GLES3.missing", "no"),
            new TestDescription("dEQP-GLES3.pick_me", "donotwant"),
            new TestDescription("dEQP-GLES3.pick_me", "yes")};

        List<TestDescription> allTests = Arrays.asList(testIds);

        List<TestDescription> activeTests = new ArrayList<TestDescription>();
        activeTests.add(testIds[2]);

        String expectedTrie = "{dEQP-GLES3{pick_me{yes}}}";

        DeqpTestRunner deqpTest =
            buildGlesTestRunner(3, 0, allTests, mTestsDir);
        deqpTest.addIncludeFilter("dEQP-GLES3.pick_me.yes");
        testFiltering(deqpTest, expectedTrie, activeTests);
    }

    private static int calculateDeqpLevel(int year, int month, int day) {
        return (year << 16) + (month << 8) + day;
    }

    private static int calculateVulkanVersion(int variant, int major, int minor, int patch) {
        return (variant << 29) | (major << 22) | (minor << 12) | patch;
    }

    private void runDeqpLevelTest(int deqpLevel, boolean isHandheld, boolean enableDeqpOutsideGrf, boolean enableNonHandheld, boolean expectSuccess) throws Exception {
        // Define the target test and a future caselist file date (2026).
        final TestDescription testId = new TestDescription("dEQP-GLES3.info", "version");
        final String testTrie = "{dEQP-GLES3{info{version}}}";
        final String caselistFile = "dEQP-GLES3-main-2026-03-01.txt";

        // Expected output from the simulated instrumentation run, indicating a successful pass.
        final String expectedInstrumentationOutput = buildTestProcessOutput(Collections.singletonList(testId));


        // Write the test case into the caselist file.
        String testlist = testId.getClassName() + "." + testId.getTestName() + "\n";
        FileUtil.writeToFile(testlist, new File(mTestsDir, caselistFile));

        // Configure the DeqpTestRunner.
        DeqpTestRunner deqpTest = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-package", "dEQP-GLES3");
        setter.setOptionValue("deqp-gl-config-name", "rgba8888d24s8");
        setter.setOptionValue("deqp-caselist-file", caselistFile);
        if (enableDeqpOutsideGrf) {
            setter.setOptionValue("enable-deqp-outside-grf", "true");
        }
        if (enableNonHandheld) {
            setter.setOptionValue("enable-deqp-outside-grf-non-handheld", "true");
        }
        deqpTest.setAbi(ABI);
        deqpTest.setBuildHelper(getMockBuildHelper(mTestsDir));

        // Mock basic OpenGL ES version requirement.
        expectGlVersion(3, 0);
        EasyMock.expect(mockDevice.getProperty("ro.ggi.first_api_level")).andReturn(null).anyTimes();

        String featureString = "feature:" + DeqpTestRunner.FEATURE_OPENGLES_DEQP_LEVEL + "=" + deqpLevel;
        if (isHandheld) {
            featureString = "feature:" + DeqpTestRunner.FEATURE_TOUCHSCREEN + "\n" + featureString;
        }
        EasyMock.expect(mockDevice.executeShellCommand("pm list features")).andReturn(featureString);

        if (expectSuccess) {
            // Setup mock expectations for environment preparation and cleanup.
            expectAngleSetupAndTeardown();

            // Mock the renderability query.
            expectRenderConfigQuery(3, 0);

            // Define the exact command line expected to be executed on the device.
            String commandLine = getCommandLine();

            runInstrumentationLineAndAnswer(testTrie, commandLine, expectedInstrumentationOutput);
        }

        expectTestRunStarted(deqpTest, 1);
        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();

        if (!expectSuccess) {
            mockListener.testIgnored(EasyMock.eq(testId));
            EasyMock.expectLastCall().once();
        }

        mockListener.testEnded(EasyMock.eq(testId), EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Tests that a handheld device with a dEQP level of 2025 or higher skips tests from a future
     * caselist by default when {@code enable-deqp-outside-grf} is not enabled.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_deqpLevel2025DefaultOutsideGrfDisabledIgnored() throws Exception {
        final int deqpLevel2025 = calculateDeqpLevel(2025, 3, 1);
        runDeqpLevelTest(deqpLevel2025, true /* handheld */, false /* enableDeqpOutsideGrf */, false /* enableNonHandheld */, false /* expectSuccess */);
    }

    /**
     * Tests that a handheld device with a dEQP level of 2025 or higher runs tests from a future
     * caselist when the {@code enable-deqp-outside-grf} option is enabled.
     * <p>
     * This verifies the Google Requirements Freeze (GRF) override policy. When
     * {@code enable-deqp-outside-grf} is set to true, devices claiming a dEQP level of 2025 or
     * higher should execute the test cases even if the provided caselist date (e.g., 2026) is
     * newer than the device's claimed level, provided the device is considered "handheld" (has a
     * touchscreen).
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_deqpLevel2025OutsideGrfEnabledHandheld() throws Exception {
        final int deqpLevel2025 = calculateDeqpLevel(2025, 3, 1);
        runDeqpLevelTest(deqpLevel2025, true /* handheld */, true /* enableDeqpOutsideGrf */, false /* enableNonHandheld */, true /* expectSuccess */);
    }

    /**
     * Tests that a non-handheld device with a dEQP level of 2025 or higher runs tests from a
     * future caselist when both {@code enable-deqp-outside-grf} and
     * {@code enable-deqp-outside-grf-non-handheld} options are enabled.
     * <p>
     * This verifies that the GRF override policy (normally restricted to handheld devices) can be
     * applied to non-handheld devices (devices without a touchscreen) by setting both
     * {@code enable-deqp-outside-grf} and {@code enable-deqp-outside-grf-non-handheld} to true.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_deqpLevel2025OutsideGrfEnabledNonHandheld() throws Exception {
        final int deqpLevel2025 = calculateDeqpLevel(2025, 3, 1);
        runDeqpLevelTest(deqpLevel2025, false /* handheld */, true /* enableDeqpOutsideGrf */, true /* enableNonHandheld */, true /* expectSuccess */);
    }

    /**
     * Tests that a device with a dEQP level of 2024 or below correctly skips tests from a future
     * caselist even when {@code enable-deqp-outside-grf} is enabled.
     * <p>
     * This verifies that the GRF override policy is *not* triggered for older devices. If a device
     * claims a dEQP level (e.g., 2024) that is older than the requirement for the provided
     * caselist date (e.g., 2025), and the device does not meet the 2025 GRF threshold, the tests
     * should be bypassed and reported as ignored even when {@code enable-deqp-outside-grf} is set
     * to true.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_deqpLevel2024FutureCaselistIgnored() throws Exception {
        final int deqpLevel2024 = calculateDeqpLevel(2024, 3, 1);
        runDeqpLevelTest(deqpLevel2024, true /* handheld */, true /* enableDeqpOutsideGrf */, false /* enableNonHandheld */, false /* expectSuccess */);
    }

    private static String buildVkJsonWithDriverInfo(String driverInfo) {
        return "{\n"
            + "  \"devices\" : [\n"
            + "    {\n"
            + "      \"VK_KHR_driver_properties\" : {\n"
            + "        \"driverPropertiesKHR\" : {\n"
            + "          \"driverInfo\" : \"" + driverInfo + "\"\n"
            + "        }\n"
            + "      },\n"
            + "      \"driverProperties\" : {\n"
            + "        \"driverInfo\" : \"" + driverInfo + "\"\n"
            + "      }\n"
            + "    }\n"
            + "  ]\n"
            + "}\n";
    }

    /**
     * Mocks the device features checked by FeatureUtil.isHandheld(mockDevice).
     *
     * <p>Behavior:
     * - nonHandheldFeature == null: all features return false (handheld device, GGI applies).
     * - nonHandheldFeature set (e.g. LEANBACK_FEATURE, XR_API_FEATURE): only that feature
     *   returns true (non-handheld device, exempt from GGI).
     */
    private void expectGgiHandheldFeatures(String nonHandheldFeature) throws Exception {
        for (String feature : new String[] {
            FeatureUtil.AUTOMOTIVE_FEATURE,
            FeatureUtil.PC_FEATURE,
            FeatureUtil.TV_FEATURE,
            FeatureUtil.LEANBACK_FEATURE,
            FeatureUtil.WATCH_FEATURE,
            FeatureUtil.XR_API_FEATURE,
        }) {
            EasyMock.expect(mockDevice.hasFeature(feature))
                .andReturn(feature.equals(nonHandheldFeature)).anyTimes();
        }
    }

    private void runGgiDeqpLevelTest(String ggiFirstApiLevel, String boardFirstApiLevel,
            String vendorApiLevel, boolean socEt, boolean handheld,
            String osRelease, String vkJsonOutput, String ggiDriverInfoOption,
            boolean enableGgiDeqpLevel, int caselistYear, boolean expectSuccess) throws Exception {
        runGgiDeqpLevelTest(ggiFirstApiLevel, boardFirstApiLevel, vendorApiLevel, socEt,
                            handheld ? null : FeatureUtil.LEANBACK_FEATURE,
                            osRelease, null, vkJsonOutput, ggiDriverInfoOption, enableGgiDeqpLevel,
                            caselistYear, expectSuccess);
    }

    private void runGgiDeqpLevelTest(String ggiFirstApiLevel, String boardFirstApiLevel,
            String vendorApiLevel, boolean socEt, String nonHandheldFeature,
            String osRelease, String osSdk, String vkJsonOutput, String ggiDriverInfoOption,
            boolean enableGgiDeqpLevel, int caselistYear, boolean expectSuccess) throws Exception {
        final TestDescription testId = new TestDescription("dEQP-GLES3.info", "version");
        final String testTrie = "{dEQP-GLES3{info{version}}}";
        final String caselistFile = "dEQP-GLES3-main-" + caselistYear + "-03-01.txt";
        final String expectedInstrumentationOutput =
            buildTestProcessOutput(Collections.singletonList(testId));
        FileUtil.writeToFile(testId.getClassName() + "." + testId.getTestName() + "\n",
                             new File(mTestsDir, caselistFile));

        DeqpTestRunner deqpTest = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-package", "dEQP-GLES3");
        setter.setOptionValue("deqp-gl-config-name", "rgba8888d24s8");
        setter.setOptionValue("deqp-caselist-file", caselistFile);
        if (!enableGgiDeqpLevel) {
            setter.setOptionValue("enable-ggi-deqp-level", "false");
        }
        if (ggiDriverInfoOption != null) {
            setter.setOptionValue("ggi-driver-info", ggiDriverInfoOption);
        }
        deqpTest.setAbi(ABI);
        deqpTest.setBuildHelper(getMockBuildHelper(mTestsDir));

        expectGlVersion(3, 0);
        EasyMock.expect(mockDevice.getProperty("ro.ggi.first_api_level"))
            .andReturn(ggiFirstApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.board.first_api_level"))
            .andReturn(boardFirstApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.vendor.api_level"))
            .andReturn(vendorApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.soc.et"))
            .andReturn(socEt ? "true" : null).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.build.version.release"))
            .andReturn(osRelease).anyTimes();
        if (osSdk != null) {
            EasyMock.expect(mockDevice.getProperty("ro.build.version.sdk"))
                .andReturn(osSdk).anyTimes();
        }

        // Derive the mocked claimed /vendor dEQP level from the board's launch year (YYYYMM ->
        // YYYY-03-01), defaulting to 2025 when ro.board.first_api_level is unset (non-GRF).
        final int claimedDeqpYear = (boardFirstApiLevel != null)
            ? Integer.parseInt(boardFirstApiLevel) / 100
            : 2025;
        String featureString = "feature:" + DeqpTestRunner.FEATURE_OPENGLES_DEQP_LEVEL + "="
            + calculateDeqpLevel(claimedDeqpYear, 3, 1);
        expectGgiHandheldFeatures(nonHandheldFeature);
        if (nonHandheldFeature == null) {
            featureString = "feature:" + DeqpTestRunner.FEATURE_TOUCHSCREEN + "\n" + featureString;
        } else {
            featureString = "feature:" + nonHandheldFeature + "\n" + featureString;
        }
        EasyMock.expect(mockDevice.executeShellCommand("pm list features"))
            .andReturn(featureString).anyTimes();
        if (vkJsonOutput != null) {
            EasyMock.expect(mockDevice.executeShellCommand("cmd gpu vkjson"))
                .andReturn(vkJsonOutput).anyTimes();
        }

        if (expectSuccess) {
            expectAngleSetupAndTeardown();
            expectRenderConfigQuery(3, 0);
            runInstrumentationLineAndAnswer(testTrie, getCommandLine(),
                                            expectedInstrumentationOutput);
        }
        expectTestRunStarted(deqpTest, 1);
        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();
        if (!expectSuccess) {
            mockListener.testIgnored(EasyMock.eq(testId));
            EasyMock.expectLastCall().once();
        }
        mockListener.testEnded(EasyMock.eq(testId), EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();
        expectTestRunEnded();
        runAndVerifyTest(deqpTest);
    }

    /** Non-GGI 202704 device runs 2026 caselist via its claimed 2027-03-01 level. */
    public void testRun_ggiDeqpLevel_nonGgiDeviceRunsUpToClaimedLevel() throws Exception {
        runGgiDeqpLevelTest(null, "202704", "202704", false, true, "18",
                            null, null, true, 2026, true);
    }

    /** Non-GGI 202704 device stays on frozen claimed 2027 level on A19; 2028 list ignored. */
    public void testRun_ggiDeqpLevel_nonGgiDeviceUsesClaimedLevel() throws Exception {
        runGgiDeqpLevelTest(null, "202704", "202704", false, true, "19",
                            null, null, true, 2028, false);
    }

    /** Pre-A18 chipset (202604) is outside GGI scope even if ro.ggi.first_api_level is set. */
    public void testRun_ggiDeqpLevel_preA18ChipsetNotInScope() throws Exception {
        runGgiDeqpLevelTest("202704", "202604", "202604", false, true, "18",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2027, false);
    }

    /** Pre-A18 chipset launched in 2025 (202504) is outside GGI scope. */
    public void testRun_ggiDeqpLevel_2025ChipsetNotInScope() throws Exception {
        runGgiDeqpLevelTest("202704", "202504", "202504", false, true, "18",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2026, false);
    }

    /** A18 chipset declaring ro.ggi.first_api_level=202604 (Magni) is in GGI scope per Dec VSR. */
    public void testRun_ggiDeqpLevel_202604GpuIpInScopeOnA18Chipset() throws Exception {
        runGgiDeqpLevelTest("202604", "202704", "202704", false, true, "19",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2028, true);
    }

    /** GRF-renewed chipset (ro.vendor.api_level=202704) without ro.ggi.first_api_level is outside GGI. */
    public void testRun_ggiDeqpLevel_grfRenewedPreA18GpuIpNotInScope() throws Exception {
        runGgiDeqpLevelTest(null, "202504", "202704", false, true, "18",
                            null, null, true, 2026, false);
    }

    /** SDK-form ro.ggi.first_api_level (e.g. 37) is rejected by strict YYYY04 validation. */
    public void testRun_ggiDeqpLevel_sdkFormGgiFirstApiLevelIgnored() throws Exception {
        runGgiDeqpLevelTest("37", "202704", "202704", false, true, "19",
                            null, null, true, 2028, false);
    }

    /** Non-04 month in ro.ggi.first_api_level (e.g. 202603) is rejected by strict YYYY04 check. */
    public void testRun_ggiDeqpLevel_invalidMonthGgiFirstApiLevelIgnored() throws Exception {
        runGgiDeqpLevelTest("202603", "202704", "202704", false, true, "19",
                            null, null, true, 2028, false);
    }

    /** Pre-202404 ro.ggi.first_api_level (e.g. 202304) is rejected as below minimum YYYYMM level. */
    public void testRun_ggiDeqpLevel_belowMinVendorGgiFirstApiLevelIgnored() throws Exception {
        runGgiDeqpLevelTest("202304", "202704", "202704", false, true, "19",
                            null, null, true, 2028, false);
    }

    /** Essential Tier chipset (ro.soc.et=true) is exempt from GGI; claimed level applies. */
    public void testRun_ggiDeqpLevel_essentialTierExempt() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", true, true, "19",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2028, false);
    }

    /** Non-handheld device (e.g. TV) is exempt from GGI; claimed level applies. */
    public void testRun_ggiDeqpLevel_nonHandheldExempt() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, false, "19",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2028, false);
    }

    /** XR headset (android.software.xr.api.spatial) is exempt from GGI via FeatureUtil.isHandheld. */
    public void testRun_ggiDeqpLevel_xrHeadsetExempt() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, FeatureUtil.XR_API_FEATURE,
                            "19", null, buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2028, false);
    }

    /** Non-GRF A18 chipset (ro.board.first_api_level unset, ro.vendor.api_level=202704) is GGI. */
    public void testRun_ggiDeqpLevel_nonGrfA18ChipsetInScope() throws Exception {
        runGgiDeqpLevelTest("202704", null, "202704", false, true, "18",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2027, true);
    }

    /** Pre-release codename ro.build.version.release falls back to ro.build.version.sdk. */
    public void testRun_ggiDeqpLevel_codenameOsReleaseFallsBackToSdk() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, /* nonHandheldFeature= */ null,
                            "FutureCodename", "40",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2028, true);
    }

    /** Disabling enable-ggi-deqp-level falls back to the claimed /vendor level. */
    public void testRun_ggiDeqpLevel_disabledFlagFallsBackToClaimedLevel() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "19",
                            null, "ggi-android19-2028-06-v1-acme", false, 2028, false);
    }

    /** A18 launch with an N (android18) driver parses 'cmd gpu vkjson' and runs A18 baseline. */
    public void testRun_ggiDeqpLevel_a18LaunchDriverNRunsA18Baseline() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "18",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2027, true);
    }

    /** A18 launch with an N-1 (android17) driver is floored to GGI launch release (A18). */
    public void testRun_ggiDeqpLevel_a18LaunchDriverNMinus1FlooredToLaunchRelease() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "18",
                            buildVkJsonWithDriverInfo("ggi-android17-2026-06-v1-acme"),
                            null, true, 2027, true);
    }

    /** A19 upgrade with an N-1 (android18) driver: 2028 (A19) baseline is not required. */
    public void testRun_ggiDeqpLevel_a19UpgradeDriverNMinus1Allowed() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "19",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2028, false);
    }

    /** A19 upgrade with an N (android19) driver: runs the 2028 (A19) baseline. */
    public void testRun_ggiDeqpLevel_a19UpgradeDriverNRunsA19Baseline() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "19",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2028, true);
    }

    /** A20 upgrade with an N-1 (android19) driver: 2029 (A20) baseline is not required. */
    public void testRun_ggiDeqpLevel_a20UpgradeDriverNMinus1Allowed() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "20",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2029, false);
    }

    /** A20 upgrade with an N-2 (android18) driver: floored to OS-1 (A19 -> 2028-03-01). */
    public void testRun_ggiDeqpLevel_a20UpgradeDriverNMinus2FlooredToNMinus1() throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "20",
                            buildVkJsonWithDriverInfo("ggi-android18-2027-06-v1-acme"),
                            null, true, 2028, true);
    }

    /** Beyond support window (OS=22 > 18+3) with launch+3 driver: 2031 is not required. */
    public void testRun_ggiDeqpLevel_beyondSupportWindowDriverLaunchPlus3StaysAtLaunchPlus3()
            throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "22",
                            buildVkJsonWithDriverInfo("ggi-android21-2030-06-v1-acme"),
                            null, true, 2031, false);
    }

    /** Far beyond support window (OS=23) with launch+3 driver: runs frozen 2030 baseline. */
    public void testRun_ggiDeqpLevel_farBeyondSupportWindowDriverLaunchPlus3RunsLaunchPlus3()
            throws Exception {
        runGgiDeqpLevelTest("202704", "202704", "202704", false, true, "23",
                            buildVkJsonWithDriverInfo("ggi-android21-2030-06-v1-acme"),
                            null, true, 2030, true);
    }

    /** 202604 GPU IP (Magni, launch=17) at OS=20 (in window) with N driver: runs 2029 baseline. */
    public void testRun_ggiDeqpLevel_202604GpuIpOs20InWindowDriverNRuns2029() throws Exception {
        runGgiDeqpLevelTest("202604", "202704", "202704", false, true, "20",
                            buildVkJsonWithDriverInfo("ggi-android20-2029-06-v1-acme"),
                            null, true, 2029, true);
    }

    /** 202604 GPU IP (Magni, launch=17) at OS=20 (in window) with N-1 driver: 2029 skipped. */
    public void testRun_ggiDeqpLevel_202604GpuIpOs20InWindowDriverNMinus1Skips2029()
            throws Exception {
        runGgiDeqpLevelTest("202604", "202704", "202704", false, true, "20",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2029, false);
    }

    /** 202604 GPU IP at OS=21 (past 17+3): floor frozen at 20 -> 2029-03-01 enforced. */
    public void testRun_ggiDeqpLevel_202604GpuIpOs21FrozenAtLaunchPlus3Runs2029()
            throws Exception {
        runGgiDeqpLevelTest("202604", "202704", "202704", false, true, "21",
                            buildVkJsonWithDriverInfo("ggi-android19-2028-06-v1-acme"),
                            null, true, 2029, true);
    }

    /** 202604 GPU IP at OS=21 (past 17+3) with launch+3 driver: 2030 is not required. */
    public void testRun_ggiDeqpLevel_202604GpuIpOs21FrozenAtLaunchPlus3Skips2030()
            throws Exception {
        runGgiDeqpLevelTest("202604", "202704", "202704", false, true, "21",
                            buildVkJsonWithDriverInfo("ggi-android20-2029-06-v1-acme"),
                            null, true, 2030, false);
    }

    private void runRegressionListTest(String caselistFile, String ggiFirstApiLevel,
            String boardFirstApiLevel, String vendorApiLevel, boolean socEt,
            boolean expectSuccess) throws Exception {
        runRegressionListTest(caselistFile, ggiFirstApiLevel, boardFirstApiLevel,
                              boardFirstApiLevel, vendorApiLevel, socEt, false, false, null, null,
                              2025, expectSuccess);
    }

    private void runRegressionListTest(String caselistFile, String ggiFirstApiLevel,
            String boardFirstApiLevel, String boardApiLevel, String vendorApiLevel, boolean socEt,
            boolean expectSuccess) throws Exception {
        runRegressionListTest(caselistFile, ggiFirstApiLevel, boardFirstApiLevel, boardApiLevel,
                              vendorApiLevel, socEt, false, false, null, null, 2025, expectSuccess);
    }

    private void runRegressionListTest(String caselistFile, String ggiFirstApiLevel,
            String boardFirstApiLevel, String vendorApiLevel, boolean socEt,
            boolean runRegressionsOnly, boolean enableDeltaRun, String runSpecificDeqpLevel,
            String forceDeqpLevel, int claimedDeqpYear, boolean expectSuccess) throws Exception {
        runRegressionListTest(caselistFile, ggiFirstApiLevel, boardFirstApiLevel,
                              boardFirstApiLevel, vendorApiLevel, socEt, runRegressionsOnly,
                              enableDeltaRun, runSpecificDeqpLevel, forceDeqpLevel, claimedDeqpYear,
                              expectSuccess);
    }

    private void runRegressionListTest(String caselistFile, String ggiFirstApiLevel,
            String boardFirstApiLevel, String boardApiLevel, String vendorApiLevel, boolean socEt,
            boolean runRegressionsOnly, boolean enableDeltaRun, String runSpecificDeqpLevel,
            String forceDeqpLevel, int claimedDeqpYear, boolean expectSuccess) throws Exception {
        final TestDescription testId = new TestDescription("dEQP-VK.info", "version");
        final String testTrie = "{dEQP-VK{info{version}}}";
        final String expectedInstrumentationOutput =
            buildTestProcessOutput(Collections.singletonList(testId));
        FileUtil.writeToFile(testId.getClassName() + "." + testId.getTestName() + "\n",
                             new File(mTestsDir, caselistFile));

        DeqpTestRunner deqpTest = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-package", "dEQP-VK");
        setter.setOptionValue("deqp-caselist-file", caselistFile);
        if (runRegressionsOnly) {
            setter.setOptionValue("run-regressions-only", "true");
        }
        if (enableDeltaRun) {
            setter.setOptionValue("enable-deqp-delta-run", "true");
        }
        if (runSpecificDeqpLevel != null) {
            setter.setOptionValue("run-specific-deqp-level", runSpecificDeqpLevel);
        }
        if (forceDeqpLevel != null) {
            setter.setOptionValue("force-deqp-level", forceDeqpLevel);
        }
        deqpTest.setAbi(ABI);
        deqpTest.setBuildHelper(getMockBuildHelper(mTestsDir));

        EasyMock.expect(mockDevice.getProperty("ro.ggi.first_api_level"))
            .andReturn(ggiFirstApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.board.first_api_level"))
            .andReturn(boardFirstApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.board.api_level"))
            .andReturn(boardApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.vendor.api_level"))
            .andReturn(vendorApiLevel).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.soc.et"))
            .andReturn(socEt ? "true" : null).anyTimes();
        EasyMock.expect(mockDevice.getProperty("ro.build.version.release"))
            .andReturn("18").anyTimes();

        final int vulkanHardwareVersion = calculateVulkanVersion(0, 1, 4, 0);
        String featureString = "feature:" + DeqpTestRunner.FEATURE_TOUCHSCREEN + "\n"
            + "feature:" + DeqpTestRunner.FEATURE_VULKAN_LEVEL + "=1\n"
            + "feature:" + DeqpTestRunner.FEATURE_VULKAN_DEQP_LEVEL + "="
            + calculateDeqpLevel(claimedDeqpYear, 3, 1) + "\n"
            + "feature:" + DeqpTestRunner.FEATURE_VULKAN_HARDWARE_VERSION + "="
            + vulkanHardwareVersion;
        expectGgiHandheldFeatures(null);
        EasyMock.expect(mockDevice.executeShellCommand("pm list features"))
            .andReturn(featureString).anyTimes();

        if (expectSuccess) {
            expectAngleSetupAndTeardown();
            final String vkCommandLine = String.format(
                "--deqp-caselist-file=%s --deqp-screen-rotation=unspecified "
                    + "--deqp-surface-type=window --deqp-log-images=disable "
                    + "--deqp-watchdog=enable",
                APP_DIR + CASE_LIST_FILE_NAME);
            runInstrumentationLineAndAnswer(testTrie, vkCommandLine, expectedInstrumentationOutput);
        }
        expectTestRunStarted(deqpTest, 1);
        mockListener.testStarted(EasyMock.eq(testId));
        EasyMock.expectLastCall().once();
        if (!expectSuccess) {
            mockListener.testIgnored(EasyMock.eq(testId));
            EasyMock.expectLastCall().once();
        }
        mockListener.testEnded(EasyMock.eq(testId), EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();
        expectTestRunEnded();
        runAndVerifyTest(deqpTest);
    }

    /** 2025+ GRF device (non-ET) runs vk-regressions-2026-03-01.txt even when claiming 2025-03-01. */
    public void testRun_regressionList_2025GrfDeviceRuns() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", false,
                              true);
    }

    /** 2025+ non-GRF/Pixel device (boardFirst unset, vendorApiLevel=202504) runs regressions. */
    public void testRun_regressionList_nonGrf2025DeviceRuns() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, null, "202504", false, true);
    }

    /** Pre-2025 board (including GRF-renewed chipsets) is excluded from regressions. */
    public void testRun_regressionList_pre2025BoardSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202404", "202604", false,
                              false);
    }

    /** Pre-2025 legacy board (A14=34) renewing GRF in 202704 is excluded from regressions. */
    public void testRun_regressionList_pre2025LegacyBoardGrfRenewedIn2027Skipped()
            throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "34", "202704", "202704",
                              false, false);
    }

    /** 2025 GRF chipset renewing after 4 years (202504 -> 202904) is excluded from regressions. */
    public void testRun_regressionList_2025GrfRenewedAfter4YearsSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202904", "202904",
                              false, false);
    }

    /** 2025 GRF chipset updating vendor within 4-year window (202504 -> 202604) still runs. */
    public void testRun_regressionList_2025GrfVendorUpdatedWithinWindowRuns() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202604", "202604",
                              false, true);
    }

    /** Non-GRF Pixel (boardFirst unset) upgraded 4 years later still runs regressions. */
    public void testRun_regressionList_nonGrfPixelUpgradedAfter4YearsRuns() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, null, "202904", "202504",
                              false, true);
    }

    /** Pre-2025 ro.vendor.api_level (202404) is excluded from regressions. */
    public void testRun_regressionList_pre2025VendorApiLevelSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, null, "202404", false, false);
    }

    /** Essential Tier chipset (ro.soc.et=true) is excluded from regressions. */
    public void testRun_regressionList_essentialTierSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", true,
                              false);
    }

    /** Eligible A18+ GGI device runs regressions (also covers future year pattern 2027). */
    public void testRun_regressionList_ggiDeviceRuns() throws Exception {
        runRegressionListTest("vk-regressions-2027-03-01.txt", "202704", "202704", "202704", false,
                              true);
    }

    /** --run-regressions-only skips non-regression caselists. */
    public void testRun_regressionList_runRegressionsOnlySkipsMainCaselist() throws Exception {
        runRegressionListTest("vk-main-2025-03-01.txt", null, "202504", "202504", false, true,
                              false, null, null, 2025, false);
    }

    /** --run-regressions-only runs regression caselists on eligible 2025+ non-ET devices. */
    public void testRun_regressionList_runRegressionsOnlyRunsOnEligibleDevice() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", false,
                              true, false, null, null, 2025, true);
    }

    /** --run-regressions-only skips regression caselists on ineligible (pre-2025) devices. */
    public void testRun_regressionList_runRegressionsOnlySkipsIneligibleDevice() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202404", "202404", false,
                              true, false, null, null, 2025, false);
    }

    /** --run-specific-deqp-level=2026 runs vk-regressions-2026-03-01.txt on eligible devices. */
    public void testRun_regressionList_specificYearMatchRuns() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", false,
                              false, false, "2026", null, 2025, true);
    }

    /** --run-specific-deqp-level=2025 skips vk-regressions-2026-03-01.txt even on eligible devices. */
    public void testRun_regressionList_specificYearMismatchSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", false,
                              false, false, "2025", null, 2025, false);
    }

    /** Forced dEQP level below 2026-03-01 skips vk-regressions-2026-03-01.txt on eligible devices. */
    public void testRun_regressionList_forceDeqpLevelBelowYearSkipped() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202504", "202504", false,
                              false, false, null,
                              Integer.toString(calculateDeqpLevel(2025, 3, 1)), 2025, false);
    }

    /** Forced dEQP level "all" still skips vk-regressions-2026-03-01.txt on pre-2025 devices. */
    public void testRun_regressionList_forceDeqpLevelAllSkipsPre2025Device() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202404", "202404", false,
                              false, false, null, "all", 2025, false);
    }

    /** Delta run runs vk-regressions-2026-03-01.txt on eligible devices even at level 2026. */
    public void testRun_regressionList_deltaRunRunsOnEligibleDevice() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202604", "202604", false,
                              false, true, null, null, 2026, true);
    }

    /** Delta run skips vk-regressions-2026-03-01.txt on ineligible (pre-2025) devices. */
    public void testRun_regressionList_deltaRunSkipsPre2025Device() throws Exception {
        runRegressionListTest("vk-regressions-2026-03-01.txt", null, "202404", "202404", false,
                              false, true, null, null, 2025, false);
    }

    private void runSpecificOptionsTest(String specificLevel, boolean countOnly, boolean expectMatch) throws Exception {
        final TestDescription testId = new TestDescription("dEQP-GLES3.info", "version");
        final String caselistFile = "dEQP-GLES3-main-2025-03-01.txt";
        final String testTrie = "{dEQP-GLES3{info{version}}}";

        final String expectedInstrumentationOutput = buildTestProcessOutput(Collections.singletonList(testId));

        String testlist = testId.getClassName() + "." + testId.getTestName() + "\n";
        FileUtil.writeToFile(testlist, new File(mTestsDir, caselistFile));

        DeqpTestRunner deqpTest = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-package", "dEQP-GLES3");
        setter.setOptionValue("deqp-gl-config-name", "rgba8888d24s8");
        setter.setOptionValue("deqp-caselist-file", caselistFile);
        if (specificLevel != null) {
            setter.setOptionValue("run-specific-deqp-level", specificLevel);
        }
        if (countOnly) {
            setter.setOptionValue("deqp-tests-count-only", "true");
        }
        deqpTest.setAbi(ABI);
        deqpTest.setBuildHelper(getMockBuildHelper(mTestsDir));

        if (!countOnly) {
            expectGlVersion(3, 0);

            if (expectMatch) {
                expectAngleSetupAndTeardown();

                expectRenderConfigQuery(3, 0);

                String commandLine = getCommandLine();

                runInstrumentationLineAndAnswer(testTrie, commandLine, expectedInstrumentationOutput);
            }

            expectTestRunStarted(deqpTest, 1);
            mockListener.testStarted(EasyMock.eq(testId));
            EasyMock.expectLastCall().once();

            if (!expectMatch) {
                mockListener.testIgnored(EasyMock.eq(testId));
                EasyMock.expectLastCall().once();
            }

            mockListener.testEnded(EasyMock.eq(testId), EasyMock.<HashMap<String, Metric>>notNull());
            EasyMock.expectLastCall().once();
            expectTestRunEnded();
        }

        runAndVerifyTest(deqpTest);
    }

    /**
     * Tests that custom configuration options are correctly copied to new runner shards
     * when a {@link DeqpTestRunner} is split for parallel execution.
     * <p>
     * This ensures that any command-line arguments (like specific dEQP levels or count-only flags)
     * passed to the original runner are preserved in the individual shard runners.
     *
     * @throws Exception if an error occurs during runner setup, reflection, or test execution
     */
    public void testCopyOptions() throws Exception {
        // Create a minimal set of dummy tests to allow the runner to be initialized
        Collection<TestDescription> tests = Collections.singletonList(
            new TestDescription("dEQP-GLES3.info", "version")
        );

        // Initialize the main DeqpTestRunner and set our custom command-line options
        DeqpTestRunner runner = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(runner);
        setter.setOptionValue("run-specific-deqp-level", "2020");
        setter.setOptionValue("deqp-tests-count-only", "true");
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);
        setter.setOptionValue("enable-ggi-deqp-level", "false");
        setter.setOptionValue("ggi-driver-info", "ggi-android18-2027-06-v1-acme");
        setter.setOptionValue("run-regressions-only", "true");

        // Trigger the sharding process, which creates new runner instances based on the original
        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>)runner.split();
        assertNotNull(shards);
        assertEquals(1, shards.size());

        DeqpTestRunner shard = (DeqpTestRunner)shards.get(0);

        assertEquals("2020", shard.getRunSpecificDeqpLevel());
        assertTrue(shard.getDeqpTestsCountOnly());
        assertEquals(DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER, shard.getEventReportingMode());
        assertFalse(shard.getEnableGgiDeqpLevel());
        assertEquals("ggi-android18-2027-06-v1-acme", shard.getGgiDriverInfo());
        assertTrue(shard.getRunRegressionsOnly());
    }

    /**
     * Verifies that setting the 'deqp-tests-count-only' flag successfully prevents the
     * actual execution of dEQP tests.
     * <p>
     * When this flag is true, the test runner is expected to parse the test list and count
     * the tests, but completely abort before communicating with the device instrumentation
     * or sending any execution events to the test listener.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_deqpTestsCountOnly() throws Exception {
        runSpecificOptionsTest(null, true, false);
    }

    /**
     * Verifies that the test runner executes the dEQP caselist normally when the user forces
     * execution for a specific year and that year matches the year embedded in the caselist filename.
     * <p>
     * This tests the 'run-specific-deqp-level' flag. In this scenario, we enforce the level to 2025
     * and use a caselist file named for 2025. This should bypass standard device capability checks
     * and directly run the tests.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_runSpecificDeqpLevelMatch() throws Exception {
        runSpecificOptionsTest("2025", false, true);
    }

    /**
     * Verifies that the test runner explicitly skips and ignores tests when the user forces
     * execution for a specific year, but that year does NOT match the year embedded in the
     * caselist filename.
     * <p>
     * This tests the mismatch scenario of the 'run-specific-deqp-level' flag. In this case,
     * we force the level to 2024, but provide a caselist for 2025. The runner is expected
     * to safely bypass the execution and report the tests as ignored.
     *
     * @throws Exception if an error occurs during mock setup or test execution
     */
    public void testRun_runSpecificDeqpLevelMismatch() throws Exception {
        runSpecificOptionsTest("2024", false, false);
    }

    /**
     * Test Vulkan tests on device with Vulkan supported.
     */
    public void testRun_vulkanSupported() throws Exception {
        final TestDescription testId = new TestDescription("dEQP-VK.info", "version");
        final String caselistFile = "dEQP-VK-main-2025-03-01.txt";
        final String testTrie = "{dEQP-VK{info{version}}}";

        final String expectedInstrumentationOutput = buildTestProcessOutput(Collections.singletonList(testId));


        String testlist = testId.getClassName() + "." + testId.getTestName() + "\n";
        FileUtil.writeToFile(testlist, new File(mTestsDir, caselistFile));

        DeqpTestRunner deqpTest = new DeqpTestRunner();
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-package", "dEQP-VK");
        setter.setOptionValue("deqp-caselist-file", caselistFile);
        deqpTest.setAbi(ABI);
        deqpTest.setBuildHelper(getMockBuildHelper(mTestsDir));


        final int deqpLevel2025 = calculateDeqpLevel(2025, 3, 1);
        final int vulkanHardwareVersion = calculateVulkanVersion(0, 1, 4, 0);
        expectVulkanVersion(deqpLevel2025, vulkanHardwareVersion);

        String commandLine = String.format(
            "--deqp-caselist-file=%s --deqp-screen-rotation=unspecified "
                + "--deqp-surface-type=window --deqp-log-images=disable "
                + "--deqp-watchdog=enable",
            APP_DIR + CASE_LIST_FILE_NAME);

        runInstrumentationLineAndAnswer(testTrie, commandLine, expectedInstrumentationOutput);

        expectRunAndVerifyTest(deqpTest, Collections.singletonList(testId));
    }

    private DeqpTestRunner setupTestRunner(List<TestDescription> tests, boolean enableParallelRun) throws Exception {
        return setupTestRunner(tests, enableParallelRun, true);
    }

    private DeqpTestRunner setupTestRunner(List<TestDescription> tests, boolean enableParallelRun, boolean isHandheld) throws Exception {
        DeqpTestRunner deqpTest = buildGlesTestRunner(3, 0, tests, mTestsDir);

        // The push retry backoff must not sleep in real time.
        deqpTest.setRunUtil(mockRunUtil);

        if (enableParallelRun) {
            OptionSetter setter = new OptionSetter(deqpTest);
            setter.setOptionValue("enable-deqp-parallel-run", "true");
        }

        expectGlVersion(3, 0);
        expectRenderConfigQuery(3, 0);

        String featureString = "feature:" + DeqpTestRunner.FEATURE_OPENGLES_DEQP_LEVEL + "=132580097";
        if (isHandheld) {
            featureString = "feature:" + DeqpTestRunner.FEATURE_TOUCHSCREEN + "\n" + featureString;
        } else {
            featureString = "feature:" + DeqpTestRunner.FEATURE_LEANBACK + "\n" + featureString;
        }
        EasyMock.expect(mockDevice.executeShellCommand("pm list features")).andReturn(featureString).anyTimes();

        return deqpTest;
    }

    /**
     * Test running in sequential mode when the parallel execution option is disabled.
     * <p>
     * Verifies that even with a large test count (5000 tests), the runner falls back
     * to executing the tests sequentially in multiple batches (5 batches of 1000 tests each)
     * using the default single-batch instrumentation and caselist path.
     *
     * @throws Exception if an error occurs during mock setup or execution
     */
    public void testRun_multipleBatches() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, false);

        // Mock 5 batch executions sequentially
        final int batchSize = 1000;
        for (int i = 0; i < numTests; i += batchSize) {
            List<TestDescription> subList = tests.subList(i, Math.min(i + batchSize, numTests));
            String subOutput = buildTestProcessOutput(subList);
            runInstrumentationLineAndAnswer(subList, subOutput);
        }

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test running in parallel mode when the test count is below the parallel execution threshold.
     * <p>
     * Verifies that when the parallel run option is enabled, but the test count is below
     * the threshold (e.g. 1000 tests < 5000), the runner falls back to legacy mode: the batch is
     * pushed as a single serial caselist instead of parallel caselist partitions.
     *
     * @throws Exception if an error occurs during mock setup or execution
     */
    public void testRun_parallelModeEnabled_testCountBelowThreshold_runsInLegacyMode() throws Exception {
        final int numTests = 1000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswer(tests, output);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test running in parallel mode when the test count is at or above the parallel execution threshold.
     * <p>
     * Verifies that when the parallel run option is enabled and the test count is large enough
     * (5000 tests >= threshold), the runner slices and pushes all batches to the device at once,
     * executing them in parallel with maxWorkers set to 4.
     *
     * @throws Exception if an error occurs during mock setup or execution
     */
    public void testRun_parallelModeEnabled_testCountAboveThreshold_maxWorkersFour() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswerParallel(tests, output, 5, 4);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test running in parallel mode when the test count exceeds the chunk size limit (50,000 tests).
     * <p>
     * Verifies that when the test list exceeds the chunk size limit (e.g. 55,000 tests), the runner divides
     * the tests into bounded chunks, pushing up to 50,000 tests per chunk and cleaning up remote directories
     * between chunk executions.
     */
    public void testRun_parallelModeEnabled_multipleChunks() throws Exception {
        final int numTests = 55000; // 55 batches: 50,000 tests in first chunk, 5,000 tests in second chunk
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        List<TestDescription> chunk1Tests = tests.subList(0, 50000);
        List<TestDescription> chunk2Tests = tests.subList(50000, 55000);

        String chunk1Output = buildTestProcessOutput(chunk1Tests);
        runInstrumentationLineAndAnswerParallel(chunk1Tests, chunk1Output, 50, 4);

        String chunk2Output = buildTestProcessOutput(chunk2Tests);
        runInstrumentationLineAndAnswerParallel(chunk2Tests, chunk2Output, 5, 4);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test running in parallel mode when the test count is exactly at the chunk size limit (50,000 tests).
     * <p>
     * Verifies that 50,000 tests are pushed and executed in a single chunk containing exactly 50 batch partitions.
     */
    public void testRun_parallelModeEnabled_singleChunk() throws Exception {
        final int numTests = 50000; // Exactly 50,000 tests in 1 chunk
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswerParallel(tests, output, 50, 4);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test running when parallel mode is enabled and test count is above threshold,
     * but the target device is non-handheld (e.g. TV).
     * <p>
     * Verifies that when running on a non-handheld device, the runner transparently falls back to
     * sequential execution even if parallel run is enabled and test count is above threshold.
     */
    public void testRun_parallelModeEnabled_nonHandheldDevice_fallsBackToSequential() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true, false);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        final int batchSize = 1000;
        for (int i = 0; i < numTests; i += batchSize) {
            List<TestDescription> subList = tests.subList(i, Math.min(i + batchSize, numTests));
            String subOutput = buildTestProcessOutput(subList);
            runInstrumentationLineAndAnswer(subList, subOutput);
        }

        expectRunAndVerifyTest(deqpTest, tests);
    }


    /**
     * Test running in parallel mode with a custom deqp-max-workers option value.
     */
    public void testRun_parallelModeEnabled_customMaxWorkers() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);
        setter.setOptionValue("deqp-max-workers", "8");

        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswerParallel(tests, output, 5, 8);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test that when a single test cannot be executed in parallel mode and fails again on retry,
     * the unexecuted test fails.
     */
    public void testRun_parallelMode_singleTestUnexecuted_retriedAndFailsAgain() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        List<TestDescription> passedTests = tests.subList(0, numTests - 1);
        List<TestDescription> unexecutedTests = tests.subList(numTests - 1, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): all tests except the last one passes; the last one contains no BeginTestCase
        // event, leaving getCurrentTestId() null to mark it as unexecuted.
        String output1 = buildTestProcessOutput(passedTests);
        runInstrumentationLineAndAnswerParallel(tests, output1, 5, 4);

        // 2nd run (retry in legacy mode): Empty output again.
        String output2 = buildTestProcessOutput(Collections.emptyList());
        runInstrumentationLineAndAnswer(unexecutedTests, output2);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();
        expectTestWithResult(passedTests, true);
        expectTestWithResult(unexecutedTests, false);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Tests that unexecuted multi-test batches in parallel mode are bisected on retry,
     * reducing the batch size down to 1. This ensures that persistently failing tests
     * are cleanly aborted, preventing an infinite retry loop.
     */
    public void testRun_parallelMode_multipleTestsUnexecuted_retriedBisectedAndFailsAgain() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        List<TestDescription> passedTests = tests.subList(0, numTests - 2);
        List<TestDescription> unexecutedTests = tests.subList(numTests - 2, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): the last two tests contain no BeginTestCase event and remain unexecuted.
        String output1 = buildTestProcessOutput(passedTests);
        runInstrumentationLineAndAnswerParallel(tests, output1, 5, 4);

        // 2nd run (retry in legacy mode): Empty output again. The batch of 2 tests fails to execute.
        String output2 = buildTestProcessOutput(Collections.emptyList());
        runInstrumentationLineAndAnswer(unexecutedTests, output2);

        // Bisected sub-batches: each test is retried individually (batch of size 1), fails, and is aborted.
        runInstrumentationLineAndAnswer(unexecutedTests.subList(0, 1), output2);
        runInstrumentationLineAndAnswer(unexecutedTests.subList(1, 2), output2);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();
        expectTestWithResult(passedTests, true);
        expectTestWithResult(unexecutedTests, false);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when a single test is unexecuted in parallel mode on 1st attempt,
     * it is retried and only the successful retry result is reported to the listener.
     */
    public void testRun_parallelMode_singleTestUnexecuted_retriedAndPasses() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        List<TestDescription> passedTests = tests.subList(0, numTests - 1);
        List<TestDescription> unexecutedTests = tests.subList(numTests - 1, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): the last test is unexecuted
        String output = buildTestProcessOutput(passedTests);
        runInstrumentationLineAndAnswerParallel(tests, output, 5, 4);

        // 2nd run (retry in legacy mode): passes
        String passOutput = buildTestProcessOutput(unexecutedTests);
        runInstrumentationLineAndAnswer(unexecutedTests, passOutput);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();
        expectTestWithResult(tests, true);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when a single test crashes in parallel mode and crashes again on retry,
     * the test failure is recorded once.
     */
    public void testRun_parallelMode_singleTestCrashed_retriedAndFailsAgain() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        final TestDescription crashedTest = tests.get(0);
        List<TestDescription> remainingTests = tests.subList(1, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): the first test starts and then the process crashes
        String output1 = buildIncompleteTestProcessOutput(crashedTest);
        runInstrumentationLineAndAnswerParallel(tests, output1, 5, 4);

        // 2nd sub-batch run (parallel): the crashed test is excluded (unstable), the remaining
        // 4999 tests are selected and pass
        String passOutput = buildTestProcessOutput(remainingTests);
        runInstrumentationLineAndAnswerParallel(remainingTests, passOutput, 5, 4);

        // 3rd run (retry in legacy mode): crashes again
        String output2 = buildIncompleteTestProcessOutput(crashedTest);
        runInstrumentationLineAndAnswer(Collections.singletonList(crashedTest), output2);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();
        expectTestWithResult(remainingTests, true);
        expectTestWithResult(Collections.singletonList(crashedTest), false);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when a single test crashes in parallel mode, the remaining tests in the batch are
     * recovered and executed in a subsequent sub-batch, and the crashed test is retried in legacy
     * mode. If it passes on retry, only the retry pass result is recorded to the listener.
     */
    public void testRun_parallelMode_singleTestCrashed_retriedAndPasses() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        final TestDescription crashedTest = tests.get(0);
        List<TestDescription> remainingTests = tests.subList(1, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): the first test starts and then the process crashes
        String crashOutput = buildIncompleteTestProcessOutput(crashedTest);
        runInstrumentationLineAndAnswerParallel(tests, crashOutput, 5, 4);

        // 2nd sub-batch run (parallel): the crashed test is excluded (unstable), the remaining
        // 4999 tests are selected and pass
        String remainingOutput = buildTestProcessOutput(remainingTests);
        runInstrumentationLineAndAnswerParallel(remainingTests, remainingOutput, 5, 4);

        // 3rd run (retry in legacy mode): the crashed test passes
        String passOutput = buildTestProcessOutput(Collections.singletonList(crashedTest));
        runInstrumentationLineAndAnswer(Collections.singletonList(crashedTest), passOutput);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();
        expectTestWithResult(remainingTests, true);
        expectTestWithResult(Collections.singletonList(crashedTest), true);
        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when all tests fail in parallel mode, they are retried and if they pass on retry,
     * only the retry pass results are recorded to the listener.
     */
    public void testRun_parallelMode_allTestsFailed_retriedAndPass() throws Exception {
        final int numTests = 5000;
        final int batchSize = 1000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): all tests fail
        String failOutput = buildTestProcessOutput(tests, "Fail", "Fail");
        runInstrumentationLineAndAnswerParallel(tests, failOutput, 5, 4);

        // 2nd run (retry in legacy mode): all tests are retried in 5 batches of 1000 and pass
        for (int i = 0; i < numTests; i += batchSize) {
            List<TestDescription> subList = tests.subList(i, i + batchSize);
            runInstrumentationLineAndAnswer(subList, buildTestProcessOutput(subList));
        }

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();

        // 2nd run (retry): pass recorded (initial failure in parallel mode is deferred for retry)
        expectTestWithResult(tests, true);

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when all tests fail in parallel mode and the last batch fails again on retry,
     * the failure is recorded only once (from the retried serial run).
     */
    public void testRun_parallelMode_allTestsFailed_retriedAndLastBatchFailsAgain() throws Exception {
        final int numTests = 5000;
        final int batchSize = 1000;
        List<TestDescription> tests = generateTestList(numTests);
        List<TestDescription> passedOnRetryTests = tests.subList(0, numTests - batchSize);
        List<TestDescription> failedAgainTests = tests.subList(numTests - batchSize, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run (parallel): all tests fail
        String failOutput1 = buildTestProcessOutput(tests, "Fail", "Fail");
        runInstrumentationLineAndAnswerParallel(tests, failOutput1, 5, 4);

        // 2nd run (retry in legacy mode): the first 4 batches pass, the last batch fails again
        for (int i = 0; i < passedOnRetryTests.size(); i += batchSize) {
            List<TestDescription> subList = passedOnRetryTests.subList(i, i + batchSize);
            runInstrumentationLineAndAnswer(subList, buildTestProcessOutput(subList));
        }
        String failOutput2 = buildTestProcessOutput(failedAgainTests, "Fail", "Fail");
        runInstrumentationLineAndAnswer(failedAgainTests, failOutput2);

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();

        // Initial failures are deferred for retry; only the retry results are recorded
        expectTestWithResult(passedOnRetryTests, true);
        expectTestWithResult(failedAgainTests, false);

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when tests fail in a parallel run above the parallel threshold (5000 tests),
     * the failed tests are retried in legacy mode, and only the retried result is recorded.
     */
    public void testRun_parallelMode_aboveThresholdFailed_retriedInLegacyMode() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run: 5000 tests pushed in 5 batches, executed with maxWorkers=4, all fail.
        String failOutput = buildTestProcessOutput(tests, "Fail", "Fail");
        runInstrumentationLineAndAnswerParallel(tests, failOutput, 5, 4);

        // 2nd run (retry): all 5000 tests retried in legacy mode in 5 batches of 1000 tests each, and pass.
        final int batchSize = 1000;
        for (int i = 0; i < numTests; i += batchSize) {
            List<TestDescription> subList = tests.subList(i, Math.min(i + batchSize, numTests));
            String subOutput = buildTestProcessOutput(subList);
            runInstrumentationLineAndAnswer(subList, subOutput);
        }

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();

        // Retry run: all pass (initial failures in parallel run are deferred for retry)
        expectTestWithResult(tests, true);

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test that when tests crash in a parallel run above the parallel threshold (5000 tests),
     * the crashed tests are retried in legacy mode, and only the retried result is recorded.
     */
    public void testRun_parallelMode_aboveThresholdCrashed_retriedInLegacyMode() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run: 5000 tests pushed in 5 batches, executed with maxWorkers=4, unexecuted / crashed
        String unexecutedOutput = buildTestProcessOutput(Collections.emptyList());
        runInstrumentationLineAndAnswerParallel(tests, unexecutedOutput, 5, 4);

        // 2nd run (retry): all 5000 tests retried in legacy mode in 5 batches of 1000 tests each, and pass.
        final int batchSize = 1000;
        for (int i = 0; i < numTests; i += batchSize) {
            List<TestDescription> subList = tests.subList(i, Math.min(i + batchSize, numTests));
            String subOutput = buildTestProcessOutput(subList);
            runInstrumentationLineAndAnswer(subList, subOutput);
        }

        expectTestRunStarted(deqpTest, numTests);
        expectAngleSetupAndTeardown();

        // Retry run: all pass (initial crashes in parallel run are deferred for retry)
        expectTestWithResult(tests, true);

        expectTestRunEnded();

        runAndVerifyTest(deqpTest);
    }

    /**
     * Test the retry mechanism of {@code mDevice.pushString()} in parallel mode.
     * <p>
     * Verifies that when pushing a caselist partition to the device fails on the first two
     * attempts, the runner retries up to 3 attempts, succeeds on the 3rd attempt, breaks out of
     * the retry loop, and executes the tests successfully.
     * <p>
     * The batch is above the parallel execution threshold so that the parallel caselist path is
     * exercised; below the threshold the runner would push a single legacy caselist file instead.
     */
    public void testRun_parallelMode_pushString_retrySuccess() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // Attempts 1 and 2 at pushing the first partition fail, attempt 3 succeeds.
        expectFailedPushString(DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS + "dEQP-part1.txt", 2);

        // 5000 tests pushed in 5 partitions, executed with maxWorkers=4, all pass.
        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswerParallel(tests, output, 5, 4);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test the retry mechanism of {@code mDevice.pushString()} in parallel mode when all attempts fail.
     * <p>
     * Verifies that when pushing the first caselist partition fails on all 3 attempts,
     * the runner aborts further caselist pushes for the chunk, retries the unexecuted tests
     * in legacy mode, fails to push the legacy caselist again, and throws a RuntimeException.
     */
    public void testRun_parallelMode_pushString_retryFailure() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        deqpTest.setDevice(mockDevice);

        // 1st run (initial parallel attempt):
        // Attempts 1, 2, and 3 at pushing partition 1 fail, so the remaining partitions of the
        // chunk are skipped. Instrumentation runs with empty output, and every unexecuted test
        // is added to mUnstableTests for a retry pass.
        expectFailedPushString(DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS + "dEQP-part1.txt", 3);
        String output1 = buildTestProcessOutput(Collections.emptyList());
        runInstrumentationLineAndAnswerParallel(tests, output1, 0, 4);

        // 2nd run (unstable test retry pass in legacy mode via retryUnstableTests()):
        // Attempts 1, 2, and 3 fail to push the legacy caselist file, throwing a RuntimeException.
        expectRemoveFile(APP_DIR + CASE_LIST_FILE_NAME);
        expectRemoveFile(APP_DIR + LOG_FILE_NAME);
        expectFailedPushString(APP_DIR + CASE_LIST_FILE_NAME, 3);

        expectTestRunStarted(deqpTest, numTests);
        // The RuntimeException propagates out of runTests(), so teardownTestEnvironment() is skipped.
        expectAngleSetup();
        expectTestRunEnded();

        runAndVerifyTestThrowsException(deqpTest, RuntimeException.class);
    }

    /**
     * Test that in parallel mode, when pushing a caselist partition fails after all 3 attempts,
     * all previously pushed partitions are still tried in the current run, any remaining
     * partitions in the chunk are skipped, and the unexecuted tests are subsequently retried
     * in legacy mode.
     */
    public void testRun_parallelMode_pushString_multiBatchPartialFailure() throws Exception {
        final int numTests = 5000;
        List<TestDescription> tests = generateTestList(numTests);
        List<TestDescription> pushedTests = tests.subList(0, 1000);
        List<TestDescription> remainingTests = tests.subList(1000, numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER);

        // 1st run:
        // - Partition 1 (tests 0..999) succeeds.
        // - Partition 2 (tests 1000..1999) fails all 3 push attempts.
        // - Partitions 3..5 (tests 2000..4999) are skipped (no pushString call expected).
        // Pushed tests (0..999) are executed in this run.
        expectFailedPushString(DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS + "dEQP-part2.txt", 3);
        String output1 = buildTestProcessOutput(pushedTests);
        runInstrumentationLineAndAnswerParallel(tests, output1, 1, 4);

        // 2nd run (retry in legacy mode):
        // - Remaining unexecuted tests (1000..4999) are retried in legacy mode in 4 batches of
        //   1000 tests each, and pass.
        final int batchSize = 1000;
        for (int i = 0; i < remainingTests.size(); i += batchSize) {
            List<TestDescription> subList = remainingTests.subList(i, Math.min(i + batchSize, remainingTests.size()));
            String subOutput = buildTestProcessOutput(subList);
            runInstrumentationLineAndAnswer(subList, subOutput);
        }

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test the retry mechanism of {@code mDevice.pushString()} in serial (legacy) mode.
     * <p>
     * Verifies that when pushing the caselist to the device fails on the first two attempts,
     * the runner retries up to 3 attempts, succeeds on the 3rd attempt, and executes the batch
     * successfully.
     */
    public void testRun_serialMode_pushString_retrySuccess() throws Exception {
        final int numTests = 100;
        List<TestDescription> tests = generateTestList(numTests);

        DeqpTestRunner deqpTest = setupTestRunner(tests, false);

        // Attempts 1 and 2 fail to push the legacy caselist file, attempt 3 succeeds and the
        // batch is executed.
        expectFailedPushString(APP_DIR + CASE_LIST_FILE_NAME, 2);
        String output = buildTestProcessOutput(tests);
        runInstrumentationLineAndAnswer(tests, output);

        expectRunAndVerifyTest(deqpTest, tests);
    }

    /**
     * Test the retry mechanism of {@code mDevice.pushString()} in serial (legacy) mode when all
     * attempts fail.
     * <p>
     * Verifies that when pushing the caselist to the device fails on all 3 attempts, the runner
     * gives up and throws a RuntimeException instead of executing the batch.
     */
    public void testRun_serialMode_pushString_retryFailure() throws Exception {
        final TestDescription testId = new TestDescription("dEQP-GLES3.info", "version");
        List<TestDescription> tests = Collections.singletonList(testId);

        DeqpTestRunner deqpTest = setupTestRunner(tests, false);
        deqpTest.setDevice(mockDevice);

        // Attempts 1, 2, and 3 all fail to push the legacy caselist file, throwing a
        // RuntimeException. No instrumentation command is expected.
        expectRemoveFile(APP_DIR + CASE_LIST_FILE_NAME);
        expectRemoveFile(APP_DIR + LOG_FILE_NAME);
        expectFailedPushString(APP_DIR + CASE_LIST_FILE_NAME, 3);

        expectTestRunStarted(deqpTest, 1);
        expectAngleSetup();
        expectTestRunEnded();

        runAndVerifyTestThrowsException(deqpTest, RuntimeException.class);
    }

    /**
     * Test that an invalid test event reporting mode throws an IllegalArgumentException.
     * <p>
     * Verifies that if an unsupported reporting mode is explicitly set via options,
     * the test runner immediately fails during validation.
     */
    public void testRun_invalidReportingMode_throwsIllegalArgumentException() throws Exception {
        final TestDescription testId = new TestDescription("dEQP-GLES3.info", "version");
        List<TestDescription> tests = Collections.singletonList(testId);

        DeqpTestRunner deqpTest = setupTestRunner(tests, true);
        deqpTest.setDevice(mockDevice);

        OptionSetter setter = new OptionSetter(deqpTest);
        setter.setOptionValue("deqp-test-events-reporting-mode", "invalid-parser");

        mockListener.testRunStarted(EasyMock.anyObject(), EasyMock.eq(1));
        EasyMock.expectLastCall().once();
        mockListener.testRunEnded(EasyMock.anyLong(), EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();

        expectAngleSetup();
        EasyMock.replay(mockDevice, mockListener);

        try {
            deqpTest.run(mockListener);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException e) {
            // Expected
        }
    }

    private void runAndVerifyTest(DeqpTestRunner deqpTest) throws Exception {
        EasyMock.replay(mockDevice, mockIDevice, mockListener);
        deqpTest.setDevice(mockDevice);
        deqpTest.run(mockListener);
        EasyMock.verify(mockListener, mockDevice, mockIDevice);
    }

    /**
     * Replays the device mocks, runs the test expecting {@code expectedException} to be thrown,
     * and verifies them.
     *
     * <p>{@link #mockRunUtil} is not replayed here: runners built by {@link #setupTestRunner} use
     * the shared instance already replayed in {@code setUp()}. A test injecting its own
     * {@link IRunUtil} must replay and verify it around this call.
     *
     * @param deqpTest the runner under test
     * @param expectedException the exception type the run is expected to throw
     */
    private void runAndVerifyTestThrowsException(DeqpTestRunner deqpTest,
        Class<? extends Exception> expectedException)
        throws Exception {
        EasyMock.replay(mockDevice, mockIDevice, mockListener);
        try {
            deqpTest.run(mockListener);
            fail("expected " + expectedException.getSimpleName());
        } catch (Exception ex) {
            if (!expectedException.isInstance(ex)) {
                throw ex;
            }
            // expected
        }
        EasyMock.verify(mockListener, mockDevice, mockIDevice);
    }

    private List<TestDescription> generateTestList(int numTests) {
        List<TestDescription> tests = new ArrayList<>();
        for (int i = 0; i < numTests; i++) {
            tests.add(new TestDescription("dEQP-GLES3.info", "test" + i));
        }
        return tests;
    }

    private void expectShellCommand(String command, String output) throws DeviceNotAvailableException {
        EasyMock.expect(mockDevice.executeShellCommand(EasyMock.eq(command)))
            .andReturn(output)
            .once();
    }

    private void expectShellCommandContains(String substring, String output) throws DeviceNotAvailableException {
        EasyMock.expect(mockDevice.executeShellCommand(EasyMock.contains(substring)))
            .andReturn(output)
            .once();
    }

    private void expectAngleSetup() throws Exception {
        expectShellCommand("settings delete global angle_gl_driver_selection_pkgs", "");
        expectShellCommand("settings delete global angle_gl_driver_selection_values", "");
    }

    private void expectAngleSetupAndTeardown() throws Exception {
        // Expect the calls twice: setupTestEnvironment() and teardownTestEnvironment()
        expectAngleSetup();
        expectAngleSetup();
    }

    private void expectGlVersion(int majorVersion, int minorVersion) throws Exception {
        int version = (majorVersion << 16) | minorVersion;
        EasyMock.expect(mockDevice.getProperty("ro.opengles.version"))
            .andReturn(Integer.toString(version))
            .atLeastOnce();
    }

    private void expectVulkanVersion(int deqpLevel, int vulkanHardwareVersion) throws Exception {
        int majorVersion = (vulkanHardwareVersion >> 22) & 0x7F;
        assertEquals("Only Vulkan version 1.0 is supported in this mock", 1, majorVersion);

        EasyMock.expect(mockDevice.getProperty("ro.ggi.first_api_level"))
            .andReturn(null)
            .anyTimes();

        String featureString = "feature:" + DeqpTestRunner.FEATURE_VULKAN_LEVEL + "=" + majorVersion + "\n"
                + "feature:" + DeqpTestRunner.FEATURE_VULKAN_DEQP_LEVEL + "=" + deqpLevel + "\n"
                + "feature:" + DeqpTestRunner.FEATURE_VULKAN_HARDWARE_VERSION  + "=" + vulkanHardwareVersion;
        EasyMock.expect(mockDevice.executeShellCommand("pm list features"))
            .andReturn(featureString)
            .atLeastOnce();
    }

    private void expectRenderConfigQuery(int majorVersion, int minorVersion)
        throws Exception {
        expectRenderConfigQuery(
            String.format("--deqp-gl-config-name=rgba8888d24s8 "
                              + "--deqp-screen-rotation=unspecified "
                              + "--deqp-surface-type=window "
                              + "--deqp-gl-major-version=%d "
                              + "--deqp-gl-minor-version=%d",
                          majorVersion, minorVersion));
    }

    private void expectRenderConfigQuery(String commandLine) throws Exception {
        expectRenderConfigQueryAndReturn(commandLine, "Yes");
    }

    private void expectRenderConfigQueryAndReturn(String commandLine, String output)
        throws Exception {
        final String queryOutput =
            "INSTRUMENTATION_RESULT: Supported=" + output + "\r\n"
            + "INSTRUMENTATION_CODE: 0\r\n";
        final String command = String.format(
            "am instrument %s -w -e deqpQueryType renderConfigSupported -e deqpCmdLine "
                + "\"%s\" %s",
            AbiUtils.createAbiFlag(ABI.getName()), commandLine,
            QUERY_INSTRUMENTATION_NAME);

        mockDevice.executeShellCommand(
            EasyMock.eq(command), EasyMock.<IShellOutputReceiver>notNull());

        EasyMock.expectLastCall().andAnswer(new IAnswer<Object>() {
            @Override
            public Object answer() {
                IShellOutputReceiver receiver =
                    (IShellOutputReceiver)EasyMock.getCurrentArguments()[1];

                receiver.addOutput(queryOutput.getBytes(), 0,
                                   queryOutput.length());
                receiver.flush();

                return null;
            }
        });
    }

    private void expectRemoveFile(String path) throws Exception {
        expectShellCommand("rm " + path, "");
    }

    private void expectRemoveFolder(String path) throws Exception {
        expectShellCommand("rm -rf " + path, "");
    }

    private void expectCreateDirectory(String path) throws Exception {
        expectShellCommand("mkdir -p " + path, "");
    }

    private void expectPushString(String content, String remotePath) throws Exception {
        mockDevice.pushString(content, remotePath);
        EasyMock.expectLastCall().andReturn(true).once();
    }

    /**
     * Expects {@code numFailures} consecutive failing attempts to push a caselist to
     * {@code remotePath}.
     */
    private void expectFailedPushString(String remotePath, int numFailures) throws Exception {
        mockDevice.pushString(EasyMock.<String>anyObject(), EasyMock.eq(remotePath));
        EasyMock.expectLastCall().andReturn(false).times(numFailures);
    }

    private void expectInstrumentationCommand(String logFilename, String cmd, final String output) throws Exception {
        expectInstrumentationCommand(logFilename, cmd, output, false, 4);
    }

    private void expectInstrumentationCommand(String logFilename, String cmd, final String output, boolean isParallel, int maxWorkers) throws Exception {
        final StringBuilder commandBuilder = new StringBuilder();
        commandBuilder.append(String.format(
            "am instrument %s -w -e deqpLogFilename \"%s\" -e deqpCmdLine \"%s\" "
                + "-e deqpLogData \"%s\" -e deqpEventReportingMode \"%s\"",
            AbiUtils.createAbiFlag(ABI.getName()), logFilename, cmd,
            false, DeqpTestRunner.REPORTING_MODE_NATIVE_LOG_PARSER));

        if (isParallel) {
            commandBuilder.append(String.format(
                " -e deqpEnableParallel \"true\" -e deqpCaselistDir \"%s\" -e deqpLogDir \"%s\" -e deqpMaxWorkers \"%d\"",
                DeqpTestRunner.APP_DIR_PARALLEL_CASELISTS, DeqpTestRunner.APP_DIR_PARALLEL_LOGS, maxWorkers));
        }

        commandBuilder.append(String.format(" %s", INSTRUMENTATION_NAME));
        String command = commandBuilder.toString();

        mockDevice.executeShellV2CommandNoRecovery(
            EasyMock.eq(command), EasyMock.<IShellOutputReceiver>notNull(),
            EasyMock.anyLong(), EasyMock.isA(TimeUnit.class));

        EasyMock.expectLastCall().andAnswer(new IAnswer<Object>() {
            @Override
            public Object answer() {
                IShellOutputReceiver receiver =
                    (IShellOutputReceiver)EasyMock.getCurrentArguments()[1];

                receiver.addOutput(output.getBytes(), 0, output.length());
                receiver.flush();

                return null;
            }
        });
    }

    private void expectTestRunStarted(DeqpTestRunner deqpTest, int testCount) {
        mockListener.testRunStarted(getTestId(deqpTest), testCount);
        EasyMock.expectLastCall().once();
    }

    private void expectTestRunEnded() {
        mockListener.testRunEnded(EasyMock.anyLong(), EasyMock.<HashMap<String, Metric>>notNull());
        EasyMock.expectLastCall().once();
    }

    private void expectTestWithResult(Collection<TestDescription> tests, boolean passed) {
        for (TestDescription testId : tests) {
            mockListener.testStarted(EasyMock.eq(testId));
            EasyMock.expectLastCall().once();
            if (!passed) {
                mockListener.testFailed(EasyMock.eq(testId), (String)EasyMock.anyObject());
                EasyMock.expectLastCall().once();
            }
            mockListener.testEnded(EasyMock.eq(testId), EasyMock.<HashMap<String, Metric>>notNull());
            EasyMock.expectLastCall().once();
        }
    }

    private void expectRunAndVerifyTest(DeqpTestRunner deqpTest, Collection<TestDescription> tests) throws Exception {
        expectTestRunStarted(deqpTest, tests.size());
        expectAngleSetupAndTeardown();
        expectTestWithResult(tests, true);
        expectTestRunEnded();
        runAndVerifyTest(deqpTest);
    }

    public void testSplit_parallelDisabled_usesLegacyBatchLimit() throws Exception {
        List<TestDescription> tests = new ArrayList<>();
        for (int i = 0; i < 2500; i++) {
            tests.add(new TestDescription("dEQP-GLES3.test", "test_" + i));
        }
        DeqpTestRunner runner = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(runner);
        setter.setOptionValue("enable-deqp-parallel-run", "false");

        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>) runner.split();
        assertEquals(3, shards.size());
        assertEquals(1000, ((DeqpTestRunner) shards.get(0)).getTestInstance().size());
        assertEquals(1000, ((DeqpTestRunner) shards.get(1)).getTestInstance().size());
        assertEquals(500, ((DeqpTestRunner) shards.get(2)).getTestInstance().size());
    }

    public void testSplit_parallelEnabled_smallCaselist_dividesEvenly() throws Exception {
        List<TestDescription> tests = new ArrayList<>();
        for (int i = 0; i < 10000; i++) {
            tests.add(new TestDescription("dEQP-GLES3.test", "test_" + i));
        }
        DeqpTestRunner runner = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(runner);
        setter.setOptionValue("enable-deqp-parallel-run", "true");
        setter.setOptionValue("deqp-max-workers", "4");

        // ITestSuite rejects a shard count hint of 1 or less, and ModuleSplitter then doubles the
        // hint for dynamic modules before clamping it to MAX_MODULE_LOCAL_SHARDING (8). A module
        // therefore never sees a hint below 4 in a suite run, so testing against 2 would exercise
        // a code path that cannot occur in production.
        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>) runner.split(4);
        assertEquals(2, shards.size());
        assertEquals(5000, ((DeqpTestRunner) shards.get(0)).getTestInstance().size());
        assertEquals(5000, ((DeqpTestRunner) shards.get(1)).getTestInstance().size());

        int totalShardedTests = 0;
        for (IRemoteTest shard : shards) {
            totalShardedTests += ((DeqpTestRunner) shard).getTestInstance().size();
        }
        assertEquals(10000, totalShardedTests);
    }

    /**
     * Pins the exact shard plan produced by progressive batch sizing.
     *
     * <p>With 100,000 tests, a shard count hint of 4 and 4 workers:
     * {@code baseDivisor = (4 * 4) / 2 = 8}, so {@code baseChunk = 100000 / 8 = 12500} and
     * {@code minChunk = max(4000, 4 * 1000) = 4000}. Shards stay flat at 12,500 while more than
     * 30% of the tests remain, then shrink linearly towards {@code minChunk}.
     *
     * <p>The trailing shard of 282 is what is left once the taper runs out. It is below the
     * parallel execution threshold, so it runs single-threaded on device. That is accepted
     * behaviour, not a bug, and this test records it so a future change to the taper is visible
     * in the diff rather than silent.
     */
    public void testSplit_parallelEnabled_largeCaselist_usesProgressiveTapering() throws Exception {
        List<TestDescription> tests = new ArrayList<>();
        for (int i = 0; i < 100000; i++) {
            tests.add(new TestDescription("dEQP-GLES3.test", "test_" + i));
        }
        DeqpTestRunner runner = buildGlesTestRunner(3, 0, tests, mTestsDir);
        OptionSetter setter = new OptionSetter(runner);
        setter.setOptionValue("enable-deqp-parallel-run", "true");
        setter.setOptionValue("deqp-max-workers", "4");

        // 4 is the smallest hint reachable in production (see the note on the test above).
        ArrayList<IRemoteTest> shards = (ArrayList<IRemoteTest>) runner.split(4);

        final int[] expected = {12500, 12500, 12500, 12500, 12500, 12500, 11083, 7943, 5692, 282};
        assertEquals("Unexpected shard count", expected.length, shards.size());

        int totalShardedTests = 0;
        for (int i = 0; i < expected.length; i++) {
            int actual = ((DeqpTestRunner) shards.get(i)).getTestInstance().size();
            assertEquals("Shard " + i + " has the wrong size", expected[i], actual);
            totalShardedTests += actual;
        }
        assertEquals("Sharding lost or duplicated tests", 100000, totalShardedTests);
    }
}