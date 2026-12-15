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
import com.android.compatibility.common.util.PropertyUtil;
import com.android.ddmlib.AdbCommandRejectedException;
import com.android.ddmlib.IShellOutputReceiver;
import com.android.ddmlib.MultiLineReceiver;
import com.android.ddmlib.ShellCommandUnresponsiveException;
import com.android.ddmlib.TimeoutException;
import com.android.tradefed.build.IBuildInfo;
import com.android.tradefed.config.Option;
import com.android.tradefed.config.OptionClass;
import com.android.tradefed.device.DeviceNotAvailableException;
import com.android.tradefed.device.IManagedTestDevice;
import com.android.tradefed.device.ITestDevice;
import com.android.tradefed.error.HarnessRuntimeException;
import com.android.tradefed.log.LogUtil.CLog;
import com.android.tradefed.metrics.proto.MetricMeasurement.Metric;
import com.android.tradefed.result.ByteArrayInputStreamSource;
import com.android.tradefed.result.ITestInvocationListener;
import com.android.tradefed.result.LogDataType;
import com.android.tradefed.result.TestDescription;
import com.android.tradefed.result.error.DeviceErrorIdentifier;
import com.android.tradefed.result.error.TestErrorIdentifier;
import com.android.tradefed.testtype.IAbi;
import com.android.tradefed.testtype.IAbiReceiver;
import com.android.tradefed.testtype.IBuildReceiver;
import com.android.tradefed.testtype.IDeviceTest;
import com.android.tradefed.testtype.IRemoteTest;
import com.android.tradefed.testtype.IRuntimeHintProvider;
import com.android.tradefed.testtype.IShardableTest;
import com.android.tradefed.testtype.ITestCollector;
import com.android.tradefed.testtype.ITestFilterReceiver;
import com.android.tradefed.util.AbiUtils;
import com.android.tradefed.util.FileUtil;
import com.android.tradefed.util.IRunUtil;
import com.android.tradefed.util.RunInterruptedException;
import com.android.tradefed.util.RunUtil;
import com.google.common.annotations.VisibleForTesting;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Test runner for dEQP tests
 *
 * Supports running drawElements Quality Program tests found under
 * external/deqp.
 */
@OptionClass(alias = "deqp-test-runner")
public class DeqpTestRunner
    implements IBuildReceiver, IDeviceTest, ITestFilterReceiver, IAbiReceiver,
               IShardableTest, ITestCollector, IRuntimeHintProvider {
    private static final String DEQP_ONDEVICE_APK = "com.drawelements.deqp.apk";
    private static final String DEQP_ONDEVICE_PKG = "com.drawelements.deqp";
    protected static final String APK_INSTRUMENTATION_NAME =
        DEQP_ONDEVICE_PKG + "/com.drawelements.deqp.testercore.DeqpInstrumentation";
    protected static final String INCOMPLETE_LOG_MESSAGE =
        "Crash: Incomplete test log";
    protected static final String TIMEOUT_LOG_MESSAGE = "Timeout: Test timeout";
    private static final String SKIPPED_INSTANCE_LOG_MESSAGE =
        "Configuration skipped";
    public static final String ASSUMPTION_FAILURE_DEQP_LEVEL_LOG_MESSAGE =
        "Features to be tested are not supported by device";
    protected static final String NOT_EXECUTABLE_LOG_MESSAGE =
        "Abort: Test cannot be executed";
    protected static final String APP_DIR = "/sdcard/";
    protected static final String CASE_LIST_FILE_NAME = "dEQP-TestCaseList.txt";
    protected static final String LOG_FILE_NAME = "TestLog.qpa";
    protected static final String APP_DIR_PARALLEL_CASELISTS = APP_DIR + "deqpparallel/caselists/";
    protected static final String APP_DIR_PARALLEL_LOGS = APP_DIR + "deqpparallel/logs/";
    public static final String FEATURE_LANDSCAPE =
        "android.hardware.screen.landscape";
    public static final String FEATURE_PORTRAIT =
        "android.hardware.screen.portrait";
    public static final String FEATURE_VULKAN_LEVEL =
        "android.hardware.vulkan.level";
    public static final String FEATURE_VULKAN_DEQP_LEVEL =
        "android.software.vulkan.deqp.level";
    public static final String FEATURE_VULKAN_HARDWARE_VERSION =
        "android.hardware.vulkan.version";
    public static final String FEATURE_OPENGLES_DEQP_LEVEL =
        "android.software.opengles.deqp.level";

    public static final String FEATURE_TOUCHSCREEN =
        "android.hardware.touchscreen";
    public static final String FEATURE_LEANBACK =
        "android.software.leanback";
    public static final String FEATURE_WATCH =
        "android.hardware.type.watch";
    public static final String FEATURE_AUTOMOTIVE =
        "android.hardware.type.automotive";
    public static final String FEATURE_PC =
        "android.hardware.type.pc";

    private static final int TESTCASE_BATCH_LIMIT = 1000;
    private static final int DEQP_PARALLEL_MAX_BATCHES_PER_CHUNK = 50;
    private static final int DEQP_PARALLEL_CHUNK_SIZE =
        DEQP_PARALLEL_MAX_BATCHES_PER_CHUNK * TESTCASE_BATCH_LIMIT;
    private static final double DEQP_PARALLEL_TAIL_RATIO = 0.3;
    private static final int UNRESPONSIVE_CMD_TIMEOUT_MS_DEFAULT =
        10 * 60 * 1000; // 10min
    private static final int DEQP_PARALLEL_EXECUTION_THRESHOLD = 4000;
    private static final int DEQP_DEFAULT_MAX_WORKERS = 4;
    private static final int PUSH_STRING_MAX_ATTEMPTS = 3;
    private static final int PUSH_STRING_RETRY_DELAY_MS = 1000;
    private static final int R_API_LEVEL = 30;
    private static final int DEQP_LEVEL_R_2020 = 132383489;
    private static final int DEQP_LEVEL_B_2025 = 132711169;
    private static final int REGRESSIONS_MIN_LAUNCH_API_LEVEL = 202504;
    private static final int GRF_RENEWAL_YEARS = 4;
    private static final int MIN_VENDOR_API_LEVEL = 202404;
    private static final int GGI_MIN_API_LEVEL = 202704;
    private static final int GGI_SUPPORT_WINDOW_UPGRADES = 3;
    private static final int GGI_YEAR_TO_RELEASE_OFFSET = 2009;
    private static final int GGI_SDK_TO_RELEASE_OFFSET = 20;
    private static final Pattern VENDOR_API_LEVEL_PATTERN =
        Pattern.compile("^\\d{4}04$");
    private static final Pattern DATED_CASELIST_PATTERN =
        Pattern.compile("-(main|regressions)-(\\d{4})-(\\d{2})-(\\d{2})\\.txt$");
    private static final Pattern GGI_DRIVER_INFO_PATTERN =
        Pattern.compile("^ggi-android(\\d+)-(\\d{4})-(\\d{2})");
    private static final Pattern VKJSON_DRIVER_INFO_PATTERN =
        Pattern.compile("\"driverInfo\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern OS_RELEASE_PREFIX_PATTERN =
        Pattern.compile("^(\\d+)");

    protected static final String ANGLE_NONE = "none";
    protected static final String ANGLE_VULKAN = "vulkan";
    protected static final String ANGLE_OPENGLES = "opengles";

    protected static final String REPORTING_MODE_JAVA_LOG_PARSER = "java-parser";
    protected static final String REPORTING_MODE_NATIVE_LOG_PARSER = "native-parser";

    // !NOTE: There's a static method copyOptions() for copying options during
    // split. If you add state update copyOptions() as appropriate!

    @Option(name = "timeout",
            description =
                "Timeout for unresponsive tests in milliseconds. Default: " +
                UNRESPONSIVE_CMD_TIMEOUT_MS_DEFAULT,
            importance = Option.Importance.NEVER)
    private long mUnresponsiveCmdTimeoutMs =
        UNRESPONSIVE_CMD_TIMEOUT_MS_DEFAULT;
    @Option(name = "deqp-package",
            description =
                "Name of the deqp module used. Determines GLES version.",
            importance = Option.Importance.ALWAYS)
    private String mDeqpPackage;
    @Option(name = "deqp-gl-config-name",
            description =
                "GL render target config. See deqp documentation for syntax. ",
            importance = Option.Importance.NEVER)
    private String mConfigName = "";
    @Option(name = "deqp-caselist-file",
            description = "File listing the names of the cases to be run.",
            importance = Option.Importance.ALWAYS)
    private String mCaselistFile;
    @Option(name = "deqp-screen-rotation",
            description = "Screen orientation. Defaults to 'unspecified'",
            importance = Option.Importance.NEVER)
    private String mScreenRotation = "unspecified";
    @Option(
        name = "deqp-surface-type",
        description =
            "Surface type ('window', 'pbuffer', 'fbo'). Defaults to 'window'",
        importance = Option.Importance.NEVER)
    private String mSurfaceType = "window";
    @Option(
        name = "deqp-config-required",
        description =
            "Is current config required if API is supported? Defaults to false.",
        importance = Option.Importance.NEVER)
    private boolean mConfigRequired = false;
    @Option(
        name = "include-filter",
        description =
            "Test include filter. '*' is zero or more letters. '.' has no special meaning.")
    protected List<String> mIncludeFilters = new ArrayList<>();
    @Option(name = "include-filter-file",
            description = "Load list of includes from the files given.")
    private List<String> mIncludeFilterFiles = new ArrayList<>();
    @Option(
        name = "exclude-filter",
        description =
            "Test exclude filter. '*' is zero or more letters. '.' has no special meaning.")
    protected List<String> mExcludeFilters = new ArrayList<>();
    @Option(name = "exclude-filter-file",
            description = "Load list of excludes from the files given.")
    private List<String> mExcludeFilterFiles = new ArrayList<>();
    @Option(
        name = "enable-incremental-deqp",
        description = "enables incremental dEQP to load and run specific tests.")
    private boolean mEnableIncrementalDeqp = false;
    @Option(
        name = "incremental-deqp-include-file",
        description =
            "Load list of includes from the files given for incremental dEQP.")
    private List<String> mIncrementalDeqpIncludeFiles = new ArrayList<>();
    @Option(
        name = "enable-deqp-delta-run",
        description = "enables running dEQP tests only above the device deqp level")
    private boolean mEnableDeqpDeltaRun = false;
    @Option(
        name = "collect-tests-only",
        description =
            "Only invoke the instrumentation to collect list of applicable test "
            +
            "cases. All test run callbacks will be triggered, but test execution will "
            + "not be actually carried out.")
    private boolean mCollectTestsOnly = false;
    @Option(name = "runtime-hint", isTimeVal = true,
            description =
                "The estimated config runtime. Defaults to 200ms x num tests.")
    private long mRuntimeHint = -1;

    @Option(name = "collect-raw-logs",
            description = "whether to collect raw deqp test log data")
    protected boolean mLogData = false;

    @Option(
        name = "deqp-use-angle",
        description =
            "ANGLE backend ('none', 'vulkan', 'opengles'). Defaults to 'none' (don't use ANGLE)",
        importance = Option.Importance.NEVER)
    protected String mAngle = "none";

    @Option(name = "disable-watchdog",
            description = "Disable the native testrunner's per-test watchdog.")
    private boolean mDisableWatchdog = false;

    @Option(
        name = "force-deqp-level",
        description =
            "Force dEQP level to a specific level instead of device dEQP level. "
            + "'all' enforces all dEQP tests to run")
    private String mForceDeqpLevel = "";

    @Option(
        name = "run-specific-deqp-level",
        description =
            "Run dEQP for a specific level instead of device dEQP level. ")
    private String mRunSpecificDeqpLevel = "";

    @Option(
        name = "deqp-tests-count-only",
        description =
            "Showing only the count of number of test cases ")
    private boolean mDeqpTestsCountOnly = false;

    @Option(
        name = "enable-deqp-outside-grf",
        description =
            "Feature flag to enable or disable deqp test runs outside of GRF")
    private boolean mEnableDeqpOutsideGrf = false;

    @Option(
        name = "enable-deqp-outside-grf-non-handheld",
        description =
            "Feature flag to enable or disable deqp test runs outside of GRF for non handheld devices")
    private boolean mEnableDeqpOutsideGrfNonHandheld = false;

    @Option(
        name = "enable-ggi-deqp-level",
        description =
            "For GGI devices (ro.ggi.first_api_level set on A18+ non-ET handheld chipsets), "
            + "use the dEQP level of the driver's GGI release instead of the claimed level")
    private boolean mEnableGgiDeqpLevel = true;

    @Option(
        name = "ggi-driver-info",
        description =
            "Optional override for the GGI driverInfo string (ggi-android<N>-YYYY-MM...) "
            + "instead of querying 'cmd gpu vkjson' on the device")
    private String mGgiDriverInfo = "";

    @Option(
        name = "run-regressions-only",
        description =
            "Triage-only flag to run only curated regressions caselists and skip "
            + "non-regression caselists")
    private boolean mRunRegressionsOnly = false;

    @Option(
        name = "enable-deqp-parallel-run",
        description =
            "Feature flag to enable dEQP tests parallel run")
    private boolean mEnableDeqpParallelRun = false;

    @Option(
        name = "deqp-max-workers",
        description =
            "Maximum number of parallel workers for parallel run. Default is " + DEQP_DEFAULT_MAX_WORKERS)
    private int mDeqpMaxWorkers = DEQP_DEFAULT_MAX_WORKERS;

    @Option(
        name = "deqp-test-events-reporting-mode",
        description =
            "How to report test events ('java-parser', 'native-parser'). "
            + "'java-parser' and 'native-parser' parse the qpa files. "
            + "Defaults to 'java-parser' for parallel run and 'native-parser' for standard runs.")
    private String mEventReportingMode = "";

    protected Set<TestDescription> mRemainingTests = null;
    private Map<TestDescription, Set<BatchRunConfiguration>> mTestInstances =
        null;
    private final TestInstanceResultListener mInstanceListener =
        new TestInstanceResultListener();
    private final Map<TestDescription, Integer> mTestInstabilityRatings =
        new HashMap<>();
    private final Set<TestDescription> mUnstableTests = new LinkedHashSet<>();
    private final Set<TestDescription> mErrantTests = new LinkedHashSet<>();
    private boolean mRunInLegacyMode = false;

    protected IAbi mAbi;
    protected CompatibilityBuildHelper mBuildHelper;
    protected ITestDevice mDevice;
    private Map<String, Optional<Integer>> mDeviceFeatures;
    private boolean mIsTV = false;
    private boolean mIsWatch = false;
    private boolean mIsAutomotive = false;
    private boolean mIsPC = false;
    private boolean mHasTouchscreen = false;
    private Map<String, Boolean> mConfigQuerySupportCache = new HashMap<>();
    protected IRunUtil mRunUtil = RunUtil.getDefault();
    private Set<String> mIncrementalDeqpIncludeTests = new HashSet<>();
    private static AtomicInteger totalCountOfDeqpTests = new AtomicInteger(0);

    protected IRecovery mDeviceRecovery = new Recovery();
    { mDeviceRecovery.setSleepProvider(new SleepProvider()); }

    public DeqpTestRunner() {}

    private DeqpTestRunner(
        DeqpTestRunner optionTemplate,
        Map<TestDescription, Set<BatchRunConfiguration>> tests) {
        copyOptions(this, optionTemplate);
        mTestInstances = tests;
    }

    /**
     * @param abi the ABI to run the test on
     */
    @Override
    public void setAbi(IAbi abi) {
        mAbi = abi;
    }

    @Override
    public IAbi getAbi() {
        return mAbi;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setBuild(IBuildInfo buildInfo) {
        setBuildHelper(new CompatibilityBuildHelper(buildInfo));
    }

    /**
     * Exposed for better mockability during testing. In real use, always flows
     * from setBuild() called by the framework
     */
    public void setBuildHelper(CompatibilityBuildHelper helper) {
        mBuildHelper = helper;
    }

    /**
     * Get the deqp-package option contents.
     */
    public String getPackageName() { return mDeqpPackage; }


    /**
     * Get the run-specific-deqp-level option contents.
     */
    @VisibleForTesting
    String getRunSpecificDeqpLevel() { return mRunSpecificDeqpLevel; }

    /**
     * Get the deqp-tests-count-only option contents.
     */
    @VisibleForTesting
    boolean getDeqpTestsCountOnly() { return mDeqpTestsCountOnly; }

    /**
     * Get the deqp-test-events-reporting-mode option contents.
     */
    @VisibleForTesting
    String getEventReportingMode() { return mEventReportingMode; }

    /**
     * Get the deqp-max-workers option contents.
     */
    @VisibleForTesting
    int getDeqpMaxWorkers() { return mDeqpMaxWorkers; }

    /**
     * Get the enable-ggi-deqp-level option contents.
     */
    @VisibleForTesting
    boolean getEnableGgiDeqpLevel() { return mEnableGgiDeqpLevel; }

    /**
     * Get the ggi-driver-info option contents.
     */
    @VisibleForTesting
    String getGgiDriverInfo() { return mGgiDriverInfo; }

    /**
     * Get the run-regressions-only option contents.
     */
    @VisibleForTesting
    boolean getRunRegressionsOnly() { return mRunRegressionsOnly; }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setDevice(ITestDevice device) {
        mDevice = device;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public ITestDevice getDevice() {
        return mDevice;
    }

    /**
     * Set recovery handler.
     *
     * Exposed for unit testing.
     */
    public void setRecovery(IRecovery deviceRecovery) {
        mDeviceRecovery = deviceRecovery;
    }

    /**
     * Set IRunUtil.
     *
     * Exposed for unit testing.
     */
    public void setRunUtil(IRunUtil runUtil) { mRunUtil = runUtil; }

    private static final class CapabilityQueryFailureException
        extends Exception {}

    protected TestInstanceResultListener getInstanceListener() {return mInstanceListener;}

    /**
     * dEQP test instance listener and invocation result forwarded
     */
    protected class TestInstanceResultListener {
        private BatchRunConfiguration mRunConfig;
        protected ITestInvocationListener mSink;
        protected TestDescription mCurrentTestId;
        protected boolean mGotTestResult;
        protected String mCurrentTestLog;

        private class PendingResult {
            boolean allInstancesPassed;
            Map<BatchRunConfiguration, String> testLogs;
            Map<BatchRunConfiguration, String> errorMessages;
            Set<BatchRunConfiguration> remainingConfigs;
        }

        private final Map<TestDescription, PendingResult> mPendingResults =
            new HashMap<>();

        public void setSink(ITestInvocationListener sink) { mSink = sink; }

        public void setCurrentConfig(BatchRunConfiguration runConfig) {
            mRunConfig = runConfig;
        }

        /**
         * Get currently processed test id, or null if not currently processing
         * a test case
         */
        public TestDescription getCurrentTestId() { return mCurrentTestId; }

        /**
         * Forward result to sink
         */
        protected void forwardFinalizedPendingResult(TestDescription testId) {
            if (mRemainingTests.contains(testId)) {
                final PendingResult result = mPendingResults.get(testId);

                mPendingResults.remove(testId);
                mRemainingTests.remove(testId);

                // If test failed in parallel mode (and not currently on retry or unstable), defer reporting to sink
                final boolean isStrictlyErrantOnly = !result.allInstancesPassed && !mUnstableTests.contains(testId);
                if (isStrictlyErrantOnly && isParallelMode()) {
                    mErrantTests.add(testId);
                    return;
                }

                // Forward results to the sink
                mSink.testStarted(testId);

                // Test Log
                if (mLogData) {
                    for (Map.Entry<BatchRunConfiguration, String> entry :
                         result.testLogs.entrySet()) {
                        final ByteArrayInputStreamSource source =
                            new ByteArrayInputStreamSource(
                                entry.getValue().getBytes());

                        mSink.testLog(testId.getClassName() + "." +
                                          testId.getTestName() + "@" +
                                          entry.getKey().getId(),
                                      LogDataType.XML, source);

                        source.close();
                    }
                }

                // Error message
                if (!result.allInstancesPassed) {
                    final StringBuilder errorLog = new StringBuilder();

                    for (Map.Entry<BatchRunConfiguration, String> entry :
                         result.errorMessages.entrySet()) {
                        if (errorLog.length() > 0) {
                            errorLog.append('\n');
                        }
                        errorLog.append(
                            String.format("=== with config %s ===\n",
                                          entry.getKey().getId()));
                        errorLog.append(entry.getValue());
                    }

                    mSink.testFailed(testId, errorLog.toString());
                }

                final HashMap<String, Metric> emptyMap = new HashMap<>();
                mSink.testEnded(testId, emptyMap);
            }
        }

        /**
         * Declare existence of a test and instances
         */
        public void setTestInstances(TestDescription testId,
                                     Set<BatchRunConfiguration> configs) {
            // Test instances cannot change at runtime, ignore if we have
            // already set this
            if (!mPendingResults.containsKey(testId)) {
                final PendingResult pendingResult = new PendingResult();
                pendingResult.allInstancesPassed = true;
                pendingResult.testLogs = new LinkedHashMap<>();
                pendingResult.errorMessages = new LinkedHashMap<>();
                pendingResult.remainingConfigs =
                    new HashSet<>(configs); // avoid mutating argument
                mPendingResults.put(testId, pendingResult);
            }
        }

        /**
         * Query if test instance has not yet been executed
         */
        public boolean isPendingTestInstance(TestDescription testId,
                                             BatchRunConfiguration config) {
            final PendingResult result = mPendingResults.get(testId);
            if (result == null) {
                // test is not in the current working batch of the runner, i.e.
                // it cannot be "partially" completed.
                if (!mRemainingTests.contains(testId)) {
                    // The test has been fully executed. Not pending.
                    return false;
                } else {
                    // Test has not yet been executed. Check if such instance
                    // exists
                    return mTestInstances.get(testId).contains(config);
                }
            } else {
                // could be partially completed, check this particular config
                return result.remainingConfigs.contains(config);
            }
        }

        /**
         * Fake execution of an instance with current config
         */
        public void skipTest(TestDescription testId) {
            final PendingResult result = mPendingResults.get(testId);

            result.errorMessages.put(mRunConfig, SKIPPED_INSTANCE_LOG_MESSAGE);
            result.remainingConfigs.remove(mRunConfig);

            // Pending result finished, report result
            if (result.remainingConfigs.isEmpty()) {
                forwardFinalizedPendingResult(testId);
            }
        }

        /**
         * Fake failure of an instance with current config
         */
        public void abortTest(TestDescription testId, String errorMessage) {
            final PendingResult result = mPendingResults.get(testId);

            // Mark as executed
            result.allInstancesPassed = false;
            result.errorMessages.put(mRunConfig, errorMessage);
            result.remainingConfigs.remove(mRunConfig);

            // Pending result finished, report result
            if (result.remainingConfigs.isEmpty()) {
                forwardFinalizedPendingResult(testId);
            }

            if (testId.equals(mCurrentTestId)) {
                mCurrentTestId = null;
            }
        }

        /**
         * Handles beginning of dEQP session.
         */
        protected void handleBeginSession(Map<String, String> values) {
            // ignore
        }

        /**
         * Handles end of dEQP session.
         */
        protected void handleEndSession(Map<String, String> values) {
            // ignore
        }

        /**
         * Handles beginning of dEQP testcase.
         */
        protected void handleBeginTestCase(Map<String, String> values) {
            mCurrentTestId =
                pathToIdentifier(values.get("dEQP-BeginTestCase-TestCasePath"));
            mCurrentTestLog = "";
            mGotTestResult = false;

            // mark instance as started
            if (mPendingResults.get(mCurrentTestId) != null) {
                mPendingResults.get(mCurrentTestId)
                    .remainingConfigs.remove(mRunConfig);
            } else {
                CLog.w("Got unexpected start of %s", mCurrentTestId);
            }
        }

        /**
         * Handles end of dEQP testcase.
         */
        protected void handleEndTestCase(Map<String, String> values) {
            final PendingResult result = mPendingResults.get(mCurrentTestId);

            if (result != null) {
                if (!mGotTestResult) {
                    result.allInstancesPassed = false;
                    result.errorMessages.put(mRunConfig,
                                             INCOMPLETE_LOG_MESSAGE);
                }

                if (mLogData && mCurrentTestLog != null &&
                    mCurrentTestLog.length() > 0) {
                    result.testLogs.put(mRunConfig, mCurrentTestLog);
                }

                // Pending result finished, report result
                if (result.remainingConfigs.isEmpty()) {
                    forwardFinalizedPendingResult(mCurrentTestId);
                }
            } else {
                CLog.w("Got unexpected end of %s", mCurrentTestId);
            }
            mCurrentTestId = null;
        }

        /**
         * Handles dEQP testcase result.
         */
        protected void handleTestCaseResult(Map<String, String> values) {
            String code = values.get("dEQP-TestCaseResult-Code");
            String details = values.get("dEQP-TestCaseResult-Details");

            if (mPendingResults.get(mCurrentTestId) == null) {
                CLog.w("Got unexpected result for %s", mCurrentTestId);
                mGotTestResult = true;
                return;
            }

            if (code.compareTo("Pass") == 0) {
                mGotTestResult = true;
            } else if (code.compareTo("NotSupported") == 0) {
                mGotTestResult = true;
            } else if (code.compareTo("QualityWarning") == 0) {
                mGotTestResult = true;
            } else if (code.compareTo("CompatibilityWarning") == 0) {
                mGotTestResult = true;
            } else if (code.compareTo("Fail") == 0 ||
                       code.compareTo("ResourceError") == 0 ||
                       code.compareTo("InternalError") == 0 ||
                       code.compareTo("Crash") == 0 ||
                       code.compareTo("Timeout") == 0) {
                mPendingResults.get(mCurrentTestId).allInstancesPassed = false;
                mPendingResults.get(mCurrentTestId)
                    .errorMessages.put(mRunConfig, code + ": " + details);
                mGotTestResult = true;
            } else {
                String codeError = "Unknown result code: " + code;
                mPendingResults.get(mCurrentTestId).allInstancesPassed = false;
                mPendingResults.get(mCurrentTestId)
                    .errorMessages.put(mRunConfig, codeError + ": " + details);
                mGotTestResult = true;
            }
        }

        /**
         * Handles terminated dEQP testcase.
         */
        protected void handleTestCaseTerminate(Map<String, String> values) {
            final PendingResult result = mPendingResults.get(mCurrentTestId);

            if (result != null) {
                String reason = values.get("dEQP-TerminateTestCase-Reason");
                mPendingResults.get(mCurrentTestId).allInstancesPassed = false;
                mPendingResults.get(mCurrentTestId)
                    .errorMessages.put(mRunConfig, "Terminated: " + reason);

                // Pending result finished, report result
                if (result.remainingConfigs.isEmpty()) {
                    forwardFinalizedPendingResult(mCurrentTestId);
                }
            } else {
                CLog.w("Got unexpected termination of %s", mCurrentTestId);
            }

            mCurrentTestId = null;
            mGotTestResult = true;
        }

        /**
         * Handles dEQP testlog data.
         */
        protected void handleTestLogData(Map<String, String> values) {
            mCurrentTestLog =
                mCurrentTestLog + values.get("dEQP-TestLogData-Log");
        }

        /**
         * Handles new instrumentation status message.
         */
        public void handleStatus(Map<String, String> values) {
            String eventType = values.get("dEQP-EventType");

            if (eventType == null) {
                return;
            }

            if (eventType.compareTo("BeginSession") == 0) {
                handleBeginSession(values);
            } else if (eventType.compareTo("EndSession") == 0) {
                handleEndSession(values);
            } else if (eventType.compareTo("BeginTestCase") == 0) {
                handleBeginTestCase(values);
            } else if (eventType.compareTo("EndTestCase") == 0) {
                handleEndTestCase(values);
            } else if (eventType.compareTo("TestCaseResult") == 0) {
                handleTestCaseResult(values);
            } else if (eventType.compareTo("TerminateTestCase") == 0) {
                handleTestCaseTerminate(values);
            } else if (eventType.compareTo("TestLogData") == 0) {
                handleTestLogData(values);
            }
        }

        /**
         * Signal listener that batch ended and forget incomplete results.
         */
        public void endBatch() {
            // end open test if when stream ends
            if (mCurrentTestId != null) {
                // Current instance was removed from remainingConfigs when case
                // started. Mark current instance as pending.
                if (mPendingResults.get(mCurrentTestId) != null) {
                    mPendingResults.get(mCurrentTestId)
                        .remainingConfigs.add(mRunConfig);
                } else {
                    CLog.w("Got unexpected internal state of %s",
                           mCurrentTestId);
                }
            }
            mCurrentTestId = null;
        }
    }

    /**
     * dEQP instrumentation parser
     */
    protected static class InstrumentationParser extends MultiLineReceiver {
        protected TestInstanceResultListener mListener;

        protected Map<String, String> mValues;
        protected String mCurrentName;
        protected String mCurrentValue;
        protected int mResultCode;
        protected boolean mGotExitValue = false;

        protected InstrumentationParser(){}

        public InstrumentationParser(TestInstanceResultListener listener) {
            mListener = listener;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void processNewLines(String[] lines) {
            for (String line : lines) {
                if (mValues == null)
                    mValues = new HashMap<String, String>();

                if (line.startsWith("INSTRUMENTATION_STATUS_CODE: ")) {
                    if (mCurrentName != null) {
                        mValues.put(mCurrentName, mCurrentValue);

                        mCurrentName = null;
                        mCurrentValue = null;
                    }

                    mListener.handleStatus(mValues);
                    mValues = null;
                } else if (line.startsWith("INSTRUMENTATION_STATUS: dEQP-")) {
                    if (mCurrentName != null) {
                        mValues.put(mCurrentName, mCurrentValue);

                        mCurrentValue = null;
                        mCurrentName = null;
                    }

                    String prefix = "INSTRUMENTATION_STATUS: ";
                    int nameBegin = prefix.length();
                    int nameEnd = line.indexOf('=');
                    int valueBegin = nameEnd + 1;

                    mCurrentName = line.substring(nameBegin, nameEnd);
                    mCurrentValue = line.substring(valueBegin);
                } else if (line.startsWith("INSTRUMENTATION_CODE: ")) {
                    try {
                        mResultCode = Integer.parseInt(line.substring(22));
                        mGotExitValue = true;
                    } catch (NumberFormatException ex) {
                        CLog.w("Instrumentation code format unexpected");
                    }
                } else if (mCurrentValue != null) {
                    mCurrentValue = mCurrentValue + line;
                }
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void done() {
            if (mCurrentName != null) {
                mValues.put(mCurrentName, mCurrentValue);

                mCurrentName = null;
                mCurrentValue = null;
            }

            if (mValues != null) {
                mListener.handleStatus(mValues);
                mValues = null;
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean isCancelled() {
            return false;
        }

        /**
         * Returns whether target instrumentation exited normally.
         */
        public boolean wasSuccessful() { return mGotExitValue; }

        /**
         * Returns Instrumentation return code
         */
        public int getResultCode() { return mResultCode; }
    }

    /**
     * dEQP platfom query instrumentation parser
     */
    private static class PlatformQueryInstrumentationParser
        extends MultiLineReceiver {
        private Map<String, String> mResultMap = new LinkedHashMap<>();
        private int mResultCode;
        private boolean mGotExitValue = false;

        /**
         * {@inheritDoc}
         */
        @Override
        public void processNewLines(String[] lines) {
            for (String line : lines) {
                if (line.startsWith("INSTRUMENTATION_RESULT: ")) {
                    final String parts[] = line.substring(24).split("=", 2);
                    if (parts.length == 2) {
                        mResultMap.put(parts[0], parts[1]);
                    } else {
                        CLog.w("Instrumentation status format unexpected");
                    }
                } else if (line.startsWith("INSTRUMENTATION_CODE: ")) {
                    try {
                        mResultCode = Integer.parseInt(line.substring(22));
                        mGotExitValue = true;
                    } catch (NumberFormatException ex) {
                        CLog.w("Instrumentation code format unexpected");
                    }
                }
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public boolean isCancelled() {
            return false;
        }

        /**
         * Returns whether target instrumentation exited normally.
         */
        public boolean wasSuccessful() { return mGotExitValue; }

        /**
         * Returns Instrumentation return code
         */
        public int getResultCode() { return mResultCode; }

        public Map<String, String> getResultMap() { return mResultMap; }
    }

    /**
     * Interface for sleeping.
     *
     * Exposed for unit testing
     */
    public static interface ISleepProvider {
        public void sleep(int milliseconds);
    }

    private static class SleepProvider implements ISleepProvider {
        @Override
        public void sleep(int milliseconds) {
            RunUtil.getDefault().sleep(milliseconds);
        }
    }

    /**
     * Interface for failure recovery.
     *
     * Exposed for unit testing
     */
    public static interface IRecovery {
        /**
         * Sets the sleep provider IRecovery works on
         */
        public void setSleepProvider(ISleepProvider sleepProvider);

        /**
         * Sets the device IRecovery works on
         */
        public void setDevice(ITestDevice device);

        /**
         * Informs Recovery that test execution has progressed since the last
         * recovery
         */
        public void onExecutionProgressed();

        /**
         * Tries to recover device after failed refused connection.
         *
         * @throws DeviceNotAvailableException if recovery did not succeed
         */
        public void recoverConnectionRefused()
            throws DeviceNotAvailableException;

        /**
         * Tries to recover device after abnormal execution termination or link
         * failure.
         *
         * @throws DeviceNotAvailableException if recovery did not succeed
         */
        public void recoverComLinkKilled() throws DeviceNotAvailableException;
    }

    /**
     * State machine for execution failure recovery.
     *
     * Exposed for unit testing
     */
    public static class Recovery implements IRecovery {
        private int RETRY_COOLDOWN_MS = 6000;    // 6 seconds
        private int PROCESS_KILL_WAIT_MS = 1000; // 1 second

        private static enum MachineState {
            WAIT,    // recover by waiting
            RECOVER, // recover by calling recover()
            REBOOT,  // recover by rebooting
            FAIL,    // cannot recover
        }

        private MachineState mState = MachineState.WAIT;
        private ITestDevice mDevice;
        private ISleepProvider mSleepProvider;

        private static class ProcessKillFailureException extends Exception {}

        /**
         * {@inheritDoc}
         */
        @Override
        public void setSleepProvider(ISleepProvider sleepProvider) {
            mSleepProvider = sleepProvider;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void setDevice(ITestDevice device) {
            mDevice = device;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void onExecutionProgressed() {
            mState = MachineState.WAIT;
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void recoverConnectionRefused()
            throws DeviceNotAvailableException {
            switch (mState) {
            case WAIT: // not a valid stratedy for connection refusal,
                       // fallthrough
            case RECOVER:
                // First failure, just try to recover
                CLog.w("ADB connection failed, trying to recover");
                mState = MachineState.REBOOT; // the next step is to reboot

                try {
                    recoverDevice();
                } catch (DeviceNotAvailableException ex) {
                    // chain forward
                    recoverConnectionRefused();
                }
                break;

            case REBOOT:
                // Second failure in a row, try to reboot
                CLog.w(
                    "ADB connection failed after recovery, rebooting device");
                mState = MachineState.FAIL; // the next step is to fail

                try {
                    rebootDevice();
                } catch (DeviceNotAvailableException ex) {
                    // chain forward
                    recoverConnectionRefused();
                }
                break;

            case FAIL:
                // Third failure in a row, just fail
                CLog.w("Cannot recover ADB connection");
                throw new DeviceNotAvailableException(
                    "failed to connect after reboot",
                    mDevice.getSerialNumber());
            }
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public void recoverComLinkKilled() throws DeviceNotAvailableException {
            switch (mState) {
            case WAIT:
                // First failure, just try to wait and try again
                CLog.w("ADB link failed, retrying after a cooldown period");
                mState = MachineState
                             .RECOVER; // the next step is to recover the device

                waitCooldown();

                // even if the link to deqp on-device process was killed, the
                // process might still be alive. Locate and terminate such
                // unwanted processes.
                try {
                    killDeqpProcess();
                } catch (DeviceNotAvailableException ex) {
                    // chain forward
                    recoverComLinkKilled();
                } catch (ProcessKillFailureException ex) {
                    // chain forward
                    recoverComLinkKilled();
                }
                break;

            case RECOVER:
                // Second failure, just try to recover
                CLog.w("ADB link failed, trying to recover");
                mState = MachineState.REBOOT; // the next step is to reboot

                try {
                    recoverDevice();
                    killDeqpProcess();
                } catch (DeviceNotAvailableException ex) {
                    // chain forward
                    recoverComLinkKilled();
                } catch (ProcessKillFailureException ex) {
                    // chain forward
                    recoverComLinkKilled();
                }
                break;

            case REBOOT:
                // Third failure in a row, try to reboot
                CLog.w("ADB link failed after recovery, rebooting device");
                mState = MachineState.FAIL; // the next step is to fail

                try {
                    rebootDevice();
                } catch (DeviceNotAvailableException ex) {
                    // chain forward
                    recoverComLinkKilled();
                }
                break;

            case FAIL:
                // Fourth failure in a row, just fail
                CLog.w("Cannot recover ADB connection");
                throw new DeviceNotAvailableException(
                    "link killed after reboot", mDevice.getSerialNumber(),
                    DeviceErrorIdentifier.DEVICE_UNAVAILABLE);
            }
        }

        private void waitCooldown() { mSleepProvider.sleep(RETRY_COOLDOWN_MS); }

        private Iterable<Integer> getDeqpProcessPids()
            throws DeviceNotAvailableException {
            final List<Integer> pids = new ArrayList<Integer>(2);
            final String processes =
                mDevice.executeShellCommand("ps | grep com.drawelements");
            final String[] lines = processes.split("(\\r|\\n)+");
            for (String line : lines) {
                final String[] fields = line.split("\\s+");
                if (fields.length < 2) {
                    continue;
                }

                try {
                    final int processId = Integer.parseInt(fields[1], 10);
                    pids.add(processId);
                } catch (NumberFormatException ex) {
                    continue;
                }
            }
            return pids;
        }

        private void killDeqpProcess()
            throws DeviceNotAvailableException, ProcessKillFailureException {
            for (Integer processId : getDeqpProcessPids()) {
                mDevice.executeShellCommand(
                    String.format("kill -9 %d", processId));
            }

            mSleepProvider.sleep(PROCESS_KILL_WAIT_MS);

            // check that processes actually died
            if (getDeqpProcessPids().iterator().hasNext()) {
                // a process is still alive, killing failed
                throw new ProcessKillFailureException();
            }
        }

        public void recoverDevice() throws DeviceNotAvailableException {
            ((IManagedTestDevice)mDevice).recoverDevice();
        }

        private void rebootDevice() throws DeviceNotAvailableException {
            mDevice.reboot();
        }
    }

    private static void addTestsToInstancesMap(
        File testlist, String configName, String screenRotation,
        String surfaceType, boolean required,
        Map<TestDescription, Set<BatchRunConfiguration>> instances) {

        try (final FileReader testlistInnerReader = new FileReader(testlist);
             final BufferedReader testlistReader =
                 new BufferedReader(testlistInnerReader)) {

            String testName;
            while ((testName = testlistReader.readLine()) != null) {
                testName = testName.trim();

                // Skip empty lines.
                if (testName.isEmpty()) {
                    continue;
                }

                // Lines starting with "#" are comments.
                if (testName.startsWith("#")) {
                    continue;
                }

                // If the "testName" ends with .txt, then it is a path to
                // another test list (relative to the current test list, path
                // separator is "/") that we need to read.
                if (testName.endsWith(".txt")) {
                    addTestsToInstancesMap(
                        Paths.get(testlist.getParent(), testName.split("/"))
                            .toFile(),
                        configName, screenRotation, surfaceType, required,
                        instances);
                    continue;
                }

                // Test name -> testId -> only one config -> done.
                final Set<BatchRunConfiguration> testInstanceSet =
                    new LinkedHashSet<>();
                BatchRunConfiguration config = new BatchRunConfiguration(
                    configName, screenRotation, surfaceType, required);
                testInstanceSet.add(config);
                TestDescription test = pathToIdentifier(testName);
                instances.put(test, testInstanceSet);
            }
        } catch (IOException e) {
            throw new RuntimeException(
                "Failure while reading the test case list for deqp: " +
                e.getMessage());
        }
    }

    private Set<BatchRunConfiguration>
    getTestRunConfigs(TestDescription testId) {
        return mTestInstances.get(testId);
    }

    /**
     * Get the test instance of the runner. Exposed for testing.
     */
    Map<TestDescription, Set<BatchRunConfiguration>> getTestInstance() {
        return mTestInstances;
    }

    /**
     * Converts dEQP testcase path to TestDescription.
     */
    protected static TestDescription pathToIdentifier(String testPath) {
        int indexOfLastDot = testPath.lastIndexOf('.');
        String className = testPath.substring(0, indexOfLastDot);
        String testName = testPath.substring(indexOfLastDot + 1);

        return new TestDescription(className, testName);
    }

    // \todo [2015-10-16 kalle] How unique should this be?
    protected String getId() {
        return AbiUtils.createId(mAbi.getName(), mDeqpPackage);
    }

    /**
     * Generates tescase trie from dEQP testcase paths. Used to define which
     * testcases to execute.
     */
    protected static String
    generateTestCaseTrieFromPaths(Collection<String> tests) {
        String result = "{";
        boolean first = true;

        // Add testcases to results
        for (Iterator<String> iter = tests.iterator(); iter.hasNext();) {
            String test = iter.next();
            String[] components = test.split("\\.");

            if (components.length == 1) {
                if (!first) {
                    result = result + ",";
                }
                first = false;

                result += components[0];
                iter.remove();
            }
        }

        if (!tests.isEmpty()) {
            HashMap<String, ArrayList<String>> testGroups = new HashMap<>();

            // Collect all sub testgroups
            for (String test : tests) {
                String[] components = test.split("\\.");
                ArrayList<String> testGroup = testGroups.get(components[0]);

                if (testGroup == null) {
                    testGroup = new ArrayList<String>();
                    testGroups.put(components[0], testGroup);
                }

                testGroup.add(test.substring(components[0].length() + 1));
            }

            for (String testGroup : testGroups.keySet()) {
                if (!first) {
                    result = result + ",";
                }

                first = false;
                result =
                    result + testGroup +
                    generateTestCaseTrieFromPaths(testGroups.get(testGroup));
            }
        }

        return result + "}";
    }

    /**
     * Generates testcase trie from TestDescriptions.
     */
    protected static String
    generateTestCaseTrie(Collection<TestDescription> tests) {
        ArrayList<String> testPaths = new ArrayList<String>();

        for (TestDescription test : tests) {
            testPaths.add(test.getClassName() + "." + test.getTestName());
        }

        return generateTestCaseTrieFromPaths(testPaths);
    }

    protected static class TestBatch {
        private BatchRunConfiguration mConfig;
        protected List<TestDescription> mTests;

        public BatchRunConfiguration getTestBatchConfig() {return mConfig;}
        public List<TestDescription> getTestBatchTestDescriptionList() {return mTests;}
        public void setTestBatchConfig(BatchRunConfiguration config) {mConfig = config;}
        public void setTestBatchTestDescriptionList(List<TestDescription> tests) {mTests = tests;}
    }

    private boolean isFlaggedForParallelRetry(TestDescription test) {
        return mUnstableTests.contains(test) || mErrantTests.contains(test);
    }

    /**
     * Creates a TestBatch from the given tests or null if not tests remaining.
     *
     *  @param pool List of tests to select from
     *  @param requiredConfig Select only instances with pending requiredConfig,
     * or null to select any run configuration.
     */
    protected TestBatch selectRunBatch(Collection<TestDescription> pool,
                                     BatchRunConfiguration requiredConfig) {
        // select one test (leading test) that is going to be executed and then
        // pack along as many other compatible instances as possible.
        TestDescription leadingTest = null;
        for (TestDescription test : pool) {
            if (!mRemainingTests.contains(test) || isFlaggedForParallelRetry(test)) {
                continue;
            }
            if (requiredConfig != null &&
                !getInstanceListener().isPendingTestInstance(test,
                                                          requiredConfig)) {
                continue;
            }
            leadingTest = test;
            break;
        }

        // no remaining tests?
        if (leadingTest == null) {
            return null;
        }

        BatchRunConfiguration leadingTestConfig = null;
        if (requiredConfig != null) {
            leadingTestConfig = requiredConfig;
        } else {
            for (BatchRunConfiguration runConfig :
                 getTestRunConfigs(leadingTest)) {
                if (getInstanceListener().isPendingTestInstance(leadingTest,
                                                             runConfig)) {
                    leadingTestConfig = runConfig;
                    break;
                }
            }
        }

        // test pending <=> test has a pending config
        if (leadingTestConfig == null) {
            throw new AssertionError("search postcondition failed");
        }

        final int leadingInstability = getTestInstabilityRating(leadingTest);

        final TestBatch runBatch = new TestBatch();
        runBatch.setTestBatchConfig(leadingTestConfig);
        List<TestDescription> runBatchTests = new ArrayList<>();
        runBatchTests.add(leadingTest);

        for (TestDescription test : pool) {
            if (test == leadingTest || isFlaggedForParallelRetry(test)) {
                // do not re-select the leading tests or unstable tests or errant tests
                continue;
            }
            if (!getInstanceListener().isPendingTestInstance(test,
                                                          leadingTestConfig)) {
                // select only compatible
                continue;
            }
            if (getTestInstabilityRating(test) != leadingInstability) {
                // pack along only cases in the same stability category. Packing
                // more dangerous tests along jeopardizes the stability of this
                // run. Packing more stable tests along jeopardizes their
                // stability rating.
                continue;
            }
            final int batchLimit = isParallelMode()
                    ? DEQP_PARALLEL_CHUNK_SIZE
                    : getBatchSizeLimitForInstability(leadingInstability);
            if (runBatchTests.size() >= batchLimit) {
                // Batch size is limited to DEQP_PARALLEL_CHUNK_SIZE in parallel mode,
                // or the instability-based limit in serial mode.
                break;
            }
            runBatchTests.add(test);
        }
        runBatch.setTestBatchTestDescriptionList(runBatchTests);

        return runBatch;
    }

    private int getBatchSizeLimit() {
        return TESTCASE_BATCH_LIMIT;
    }

    /**
     * Returns the smallest shard size worth producing when splitting across devices.
     *
     * <p>A shard must hold enough tests to fill every on-device worker with a full
     * {@link #TESTCASE_BATCH_LIMIT} batch, and must also clear
     * {@link #DEQP_PARALLEL_EXECUTION_THRESHOLD} so that it actually activates parallel mode once
     * it reaches the device. Without the threshold clamp, a lowered {@code deqp-max-workers}
     * (e.g. 2 -> 2 * 1000 = 2000) would produce shards that spin up the full sharding machinery
     * and then run single-threaded anyway.
     *
     * @return Minimum viable shard size in tests.
     */
    private int getMinChunkSize() {
        int workers = mDeqpMaxWorkers > 0 ? mDeqpMaxWorkers : DEQP_DEFAULT_MAX_WORKERS;
        return Math.max(DEQP_PARALLEL_EXECUTION_THRESHOLD, workers * TESTCASE_BATCH_LIMIT);
    }

    /**
     * Calculates dynamic batch limits when splitting dEQP test suites across shards.
     *
     * To ensure all connected devices stay busy and finish at approximately the same time,
     * batch sizes shrink progressively as the test run nears completion:
     *   1. Early Phase (70% remaining): Uses larger batches (up to 50,000 tests) to
     *      minimize process restarts and maximize execution speed.
     *   2. Final Phase (30% remaining): Gradually reduces batch size down to a core minimum,
     *      allowing fast devices to pick up remaining work instead of waiting idle. That minimum is
     *      the larger of the on-device worker capacity (workers x 1,000) and the parallel
     *      activation threshold, so every shard can both fill all workers and enable parallel mode.
     *
     * @param remainingTests Number of tests remaining to be assigned to shards.
     * @param totalTests Total number of tests in the test suite.
     * @param shardCountHint The attempted shard count provided by Tradefed.
     * @return Calculated batch size limit for the current shard.
     */
    private int getTaperedBatchLimit(int remainingTests, int totalTests, int shardCountHint) {
        // Fallback to legacy batch limit (1000) if parallel mode is disabled or test counts are invalid.
        if (!mEnableDeqpParallelRun || totalTests <= 0 || remainingTests <= 0) {
            return TESTCASE_BATCH_LIMIT;
        }

        int effectiveShardCount = shardCountHint > 0 ? shardCountHint : 1;
        int workers = mDeqpMaxWorkers > 0 ? mDeqpMaxWorkers : DEQP_DEFAULT_MAX_WORKERS;

        // Total active rendering streams across all assigned shards.
        int totalWorkers = effectiveShardCount * workers;
        int baseDivisor = Math.max(1, totalWorkers / 2);

        // Minimum shard size required to feed all worker cores with 1000-test batches.
        int minChunk = getMinChunkSize();

        // If the suite is smaller than the minimum chunk floor, do not shard across devices.
        if (totalTests < minChunk) {
            return totalTests;
        }

        // When total test count is too small for progressive tapering (baseChunk would collapse to minChunk),
        // distribute tests evenly across shards to produce balanced workloads.
        if (totalTests <= baseDivisor * minChunk) {
            int maxShards = Math.min(effectiveShardCount, totalTests / minChunk);
            return (int) Math.ceil((double) totalTests / Math.max(1, maxShards));
        }

        // Large batch target for the early phase (bounded between minChunk and 50,000 tests).
        int baseChunk = Math.min(DEQP_PARALLEL_CHUNK_SIZE, Math.max(minChunk, totalTests / baseDivisor));

        double remainingRatio = (double) remainingTests / totalTests;

        int targetChunk;
        if (remainingRatio > DEQP_PARALLEL_TAIL_RATIO) {
            // Early Phase: Maintain max batch size during the first 70% of execution.
            targetChunk = baseChunk;
        } else {
            // Final Phase: Linearly shrink batch size from baseChunk down to minChunk during the final 30%.
            double tailRatio = remainingRatio / DEQP_PARALLEL_TAIL_RATIO;
            targetChunk = minChunk + (int) ((baseChunk - minChunk) * tailRatio);
        }

        // Cap batch size by remaining tests to prevent over-requesting on final shard.
        return Math.min(remainingTests, Math.max(minChunk, targetChunk));
    }

    protected int getBatchNumPendingCases(TestBatch batch) {
        int numPending = 0;
        for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
            if (getInstanceListener().isPendingTestInstance(test, batch.getTestBatchConfig()) &&
                !mUnstableTests.contains(test)) {
                ++numPending;
            }
        }
        return numPending;
    }

    protected int getBatchSizeLimitForInstability(int batchInstabilityRating) {
        // reduce group size exponentially down to one
        return Math.max(1, getBatchSizeLimit() / (1 << batchInstabilityRating));
    }

    protected int getTestInstabilityRating(TestDescription testId) {
        if (mTestInstabilityRatings.containsKey(testId)) {
            return mTestInstabilityRatings.get(testId);
        } else {
            return 0;
        }
    }

    /**
     * Records test instability.
     *
     * During the initial parallel run, unstable (crashed or interrupted) tests are collected
     * in {@code mUnstableTests} to be retried in a subsequent pass instead of being aborted immediately.
     */
    protected void recordTestInstability(TestDescription testId) {
        if (isParallelMode()) {
            mUnstableTests.add(testId);
        } else {
            mTestInstabilityRatings.put(testId,
                    getTestInstabilityRating(testId) + 1);
        }
    }

    protected void clearTestInstability(TestDescription testId) {
        mTestInstabilityRatings.put(testId, 0);
    }

    /**
     * Executes all tests on the device.
     */
    private void runTests()
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        for (;;) {
            TestBatch batch = selectRunBatch(mTestInstances.keySet(), null);

            if (batch == null) {
                break;
            }

            runTestRunBatch(batch);
        }

        if (!mUnstableTests.isEmpty()) {
            retryUnstableTests();
        }

        if (!mErrantTests.isEmpty()) {
            retryErrantTests();
        }
    }

    /**
     * Helper to retry a given set of tests recorded during execution.
     */
    private void retryTests(Set<TestDescription> testsToRetry, String testType)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        final Set<TestDescription> tests = new LinkedHashSet<>(testsToRetry);
        testsToRetry.clear();

        CLog.d("Number of %s tests to be retried is : %d", testType,
                tests.size());
        for (TestDescription test : tests) {
            CLog.d("  %s.%s", test.getClassName(), test.getTestName());
        }

        mRemainingTests.addAll(tests);

        mRunInLegacyMode = true;
        try {
            runTests();
        } finally {
            mRunInLegacyMode = false;
        }
    }

    /**
     * Retries any unstable (crashed) tests recorded during parallel execution.
     */
    private void retryUnstableTests()
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        retryTests(mUnstableTests, "unstable");
    }

    /**
     * Retries any errant (failed) tests recorded during execution.
     */
    private void retryErrantTests()
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        retryTests(mErrantTests, "errant");
    }

    /**
     * Runs a TestBatch by either faking it or executing it on a device.
     */
    protected void runTestRunBatch(TestBatch batch)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        // prepare instance listener
        getInstanceListener().setCurrentConfig(batch.getTestBatchConfig());
        for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
            getInstanceListener().setTestInstances(test, getTestRunConfigs(test));
        }

        // execute only if config is executable, else fake results
        if (isSupportedRunConfiguration(batch.getTestBatchConfig())) {
            executeTestRunBatch(batch);
        } else {
            if (batch.getTestBatchConfig().isRequired()) {
                fakeFailTestRunBatch(batch);
            } else {
                fakePassTestRunBatch(batch);
            }
        }
    }

    /**
     * Checks if the runner should ignore dEQP tests completely and report nothing.
     */
    private boolean shouldBypassTestExecutionAndReporting() {
        // When the incremental dEQP attribute is set, the run is just for dEQP dependencies
        // collection and should be done by the dEQP binary. There is no need to run dEQP tests by
        // the runner.
        IBuildInfo buildInfo = mBuildHelper.getBuildInfo();
        return buildInfo.getBuildAttributes().containsKey(
            IncrementalDeqpPreparer.INCREMENTAL_DEQP_ATTRIBUTE_NAME);
    }

    private boolean isSupportedRunConfiguration(BatchRunConfiguration runConfig)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        // orientation support
        if (!BatchRunConfiguration.ROTATION_UNSPECIFIED.equals(
                runConfig.getRotation())) {
            final Map<String, Optional<Integer>> features =
                getDeviceFeatures(mDevice);

            if (isPortraitClassRotation(runConfig.getRotation()) &&
                !features.containsKey(FEATURE_PORTRAIT)) {
                return false;
            }
            if (isLandscapeClassRotation(runConfig.getRotation()) &&
                !features.containsKey(FEATURE_LANDSCAPE)) {
                return false;
            }
        }

        if (isOpenGlEsPackage()) {
            // renderability support for OpenGL ES tests
            return isSupportedGlesRenderConfig(runConfig);
        } else {
            return true;
        }
    }

    protected static final class AdbComLinkOpenError extends Exception {
        public AdbComLinkOpenError(String description, Throwable inner) {
            super(description, inner);
        }
    }

    protected static final class AdbComLinkKilledError extends Exception {
        public AdbComLinkKilledError(String description, Throwable inner) {
            super(description, inner);
        }
    }

    protected static final class AdbComLinkUnresponsiveError extends Exception {
        public AdbComLinkUnresponsiveError(String description,
                                           Throwable inner) {
            super(description, inner);
        }
    }

    /**
     * Executes a given command in adb shell
     *
     * @throws AdbComLinkOpenError if connection cannot be established.
     * @throws AdbComLinkKilledError if established connection is killed
     *     prematurely.
     */
    protected void
    executeShellCommandAndReadOutput(final String command,
                                     final IShellOutputReceiver receiver)
        throws AdbComLinkOpenError, AdbComLinkKilledError,
        DeviceNotAvailableException {
        try {
            mDevice.executeShellV2CommandNoRecovery(
                command,
                receiver,
                mUnresponsiveCmdTimeoutMs /* maxTimeToShellOutputResponse */,
                TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            // Opening connection timed out
            throw new AdbComLinkOpenError("opening connection timed out", ex);
        } catch (IOException ex) {
            // shell command channel killed
            throw new AdbComLinkKilledError("command link killed", ex);
        } catch (DeviceNotAvailableException ex) {
            // shell command halted
            throw ex;
        }
    }

    /**
     * Builds the dEQP command line flags for a batch run.
     */
    private String buildDeqpCmdLine(
            BatchRunConfiguration runConfig, boolean isParallel, boolean shouldLogData) {
        final StringBuilder deqpCmdLine = new StringBuilder();
        if (!isParallel) {
            // In serial mode, pass the single caselist file via command line.
            // In parallel mode, caselists are split into multiple partition files under
            // APP_DIR_PARALLEL_CASELISTS, which are automatically discovered and handled by the app.
            deqpCmdLine.append("--deqp-caselist-file=")
                       .append(APP_DIR).append(CASE_LIST_FILE_NAME)
                       .append(" ");
        }
        deqpCmdLine.append(getRunConfigDisplayCmdLine(runConfig));

        // If logging data is disabled or running in parallel mode, disable image output to avoid
        // disk I/O bottlenecks across multiple concurrent worker processes.
        if (!shouldLogData) {
            deqpCmdLine.append(" --deqp-log-images=disable");
        }

        // In parallel mode, disable shader source logging to prevent massive log inflation and
        // disk write contention during multi-worker execution.
        if (isParallel) {
            deqpCmdLine.append(" --deqp-log-shader-sources=disable");
        }

        if (!mDisableWatchdog) {
            deqpCmdLine.append(" --deqp-watchdog=enable");
        }
        return deqpCmdLine.toString();
    }

    /**
     * Builds the 'am instrument' command line string.
     */
    private String buildInstrumentationCommand(
            BatchRunConfiguration runConfig, boolean isParallel, int testCount) {
        final String deqpLogPath = isParallel ? APP_DIR_PARALLEL_LOGS : APP_DIR + LOG_FILE_NAME;
        // In parallel mode, log data streaming through instrumentation output is disabled
        // because worker processes write test logs directly to partition files under APP_DIR_PARALLEL_LOGS,
        // which are parsed asynchronously by parallel log parsers.
        final boolean shouldLogData = !isParallel && mLogData;
        final String deqpCmdLine = buildDeqpCmdLine(runConfig, isParallel, shouldLogData);
        // Resolved per batch into a local so that the @Option field is never mutated. Writing the
        // resolved value back would make it sticky: the first batch's mode would override the
        // isParallel based default for every subsequent batch.
        final String eventReportingMode =
            resolveEventReportingMode(mEventReportingMode, isParallel);

        final StringBuilder command = new StringBuilder("am instrument ");
        command.append(AbiUtils.createAbiFlag(mAbi.getName()))
               .append(" -w -e deqpLogFilename \"").append(deqpLogPath).append("\"")
               .append(" -e deqpCmdLine \"").append(deqpCmdLine).append("\"")
               .append(" -e deqpLogData \"").append(shouldLogData).append("\"")
               .append(" -e deqpEventReportingMode \"").append(eventReportingMode).append("\"");

        if (isParallel) {
            CLog.d("Executing batch with test count: %d, max workers: %d, in Parallel mode", testCount, mDeqpMaxWorkers);
            // Pass parallel execution configuration options to DeqpInstrumentation on the device.
            command.append(" -e deqpEnableParallel \"true\"")
                   .append(" -e deqpCaselistDir \"").append(APP_DIR_PARALLEL_CASELISTS).append("\"")
                   .append(" -e deqpLogDir \"").append(APP_DIR_PARALLEL_LOGS).append("\"")
                   .append(" -e deqpMaxWorkers \"").append(mDeqpMaxWorkers).append("\"");
        } else {
            CLog.d("Executing batch with test count: %d in Serial mode", testCount);
        }

        command.append(" ").append(APK_INSTRUMENTATION_NAME);
        return command.toString();
    }

    /**
     * Executes given test batch on a device
     */
    protected void executeTestRunBatch(TestBatch batch)
        throws DeviceNotAvailableException {
        final int testCount = batch.getTestBatchTestDescriptionList().size();
        // Batches smaller than the threshold are not worth the parallel execution overhead, so
        // they are forced to run in legacy (serial) mode.
        //
        // mRunInLegacyMode is an instance variable shared by every batch this runner executes, so
        // setting it here without restoring it would create a sticky state: once a single small
        // batch flipped it to true, every subsequent batch would be forced into legacy mode as
        // well, even when its test count is well above the threshold. The previous value is
        // therefore captured here and restored in the finally block below, which keeps the
        // override scoped to this batch only and also preserves the enclosing value when this
        // method recurses over sub batches.
        final boolean previousRunInLegacyMode = mRunInLegacyMode;
        if (testCount < DEQP_PARALLEL_EXECUTION_THRESHOLD) {
            mRunInLegacyMode = true;
        }

        try {
            final boolean isParallel = isParallelMode();
            final String command =
                buildInstrumentationCommand(batch.getTestBatchConfig(), isParallel, testCount);

            final InstrumentationParser parser =
                new InstrumentationParser(getInstanceListener());
            // attempt full run once
            executeTestRunBatchRun(batch, APK_INSTRUMENTATION_NAME, command, parser);

            // split remaining tests to two sub batches and execute both. This will
            // terminate since executeTestRunBatchRun will always progress for a
            // batch of size 1.
            final ArrayList<TestDescription> pendingTests = new ArrayList<>();

            for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
                if (getInstanceListener().isPendingTestInstance(test, batch.getTestBatchConfig())) {
                    pendingTests.add(test);
                }
            }

            if (isParallel) {
                // In the first parallel attempt, re-select and execute remaining pending tests in sub-batches.
                // Any test that is unstable or errant is excluded by selectRunBatch, allowing the
                // remaining tests in the batch to be executed in subsequent passes.
                for (;;) {
                    TestBatch subBatch = selectRunBatch(pendingTests, batch.getTestBatchConfig());

                    if (subBatch == null) {
                        break;
                    }

                    executeTestRunBatch(subBatch);
                }
            } else {
                final int divisorNdx = pendingTests.size() / 2;
                final List<TestDescription> headList =
                    pendingTests.subList(0, divisorNdx);
                final List<TestDescription> tailList =
                    pendingTests.subList(divisorNdx, pendingTests.size());

                // head
                for (;;) {
                    TestBatch subBatch = selectRunBatch(headList, batch.getTestBatchConfig());

                    if (subBatch == null) {
                        break;
                    }

                    executeTestRunBatch(subBatch);
                }

                // tail
                for (;;) {
                    TestBatch subBatch = selectRunBatch(tailList, batch.getTestBatchConfig());

                    if (subBatch == null) {
                        break;
                    }

                    executeTestRunBatch(subBatch);
                }
            }

            if (getBatchNumPendingCases(batch) != 0) {
                throw new AssertionError(
                    "executeTestRunBatch postcondition failed");
            }
        } finally {
            // Undo the batch scoped legacy mode override, including when the batch bails out with
            // an exception, so that it never becomes sticky for the batches that follow.
            mRunInLegacyMode = previousRunInLegacyMode;
        }
    }

    /**
     * Pushes a string to a remote file path with retry and backoff delay.
     *
     * @param content the string content to push
     * @param remoteFilePath the remote destination file path on device
     * @return true if pushed successfully, false if all attempts failed
     * @throws DeviceNotAvailableException if device is not available
     */
    private boolean pushStringWithRetry(String content, String remoteFilePath)
            throws DeviceNotAvailableException {
        for (int attempt = 1; attempt <= PUSH_STRING_MAX_ATTEMPTS; attempt++) {
            CLog.d("Pushing test cases to " + remoteFilePath + " (attempt " + attempt + " of "
                    + PUSH_STRING_MAX_ATTEMPTS + ")");
            if (mDevice.pushString(content, remoteFilePath)) {
                CLog.d("Successfully pushed test cases to " + remoteFilePath);
                return true;
            } else {
                CLog.w("Failed to push test cases to " + remoteFilePath + " on attempt " + attempt);
                if (attempt < PUSH_STRING_MAX_ATTEMPTS) {
                    long currentDelay = attempt * PUSH_STRING_RETRY_DELAY_MS;
                    CLog.d("Waiting %d ms before retrying push to %s", currentDelay,
                            remoteFilePath);
                    mRunUtil.sleep(currentDelay);
                }
            }
        }
        return false;
    }

    /**
     * Runs one execution pass over the given batch.
     *
     * Tries to run the batch. Always makes progress (executes instances or
     * modifies stability scores).
     */
    protected void executeTestRunBatchRun(TestBatch batch, final String instrumentationName, final String runCommand, final InstrumentationParser parser)
        throws DeviceNotAvailableException {
        if (getBatchNumPendingCases(batch) != batch.getTestBatchTestDescriptionList().size()) {
            throw new AssertionError(
                "executeTestRunBatchRun precondition failed");
        }

        checkInterrupted(); // throws if interrupted

        final boolean isParallel = isParallelMode();

        if (isParallel) {
            final List<TestDescription> testList = batch.getTestBatchTestDescriptionList();
            final String remoteCaselistsDir = APP_DIR_PARALLEL_CASELISTS;
            final String remoteLogsDir = APP_DIR_PARALLEL_LOGS;
            mDevice.executeShellCommand("rm -rf " + remoteCaselistsDir);
            mDevice.executeShellCommand("rm -rf " + remoteLogsDir);
            mDevice.executeShellCommand("mkdir -p " + remoteCaselistsDir);
            mDevice.executeShellCommand("mkdir -p " + remoteLogsDir);

            // Parallel mode is only used for the first attempt. Unstable and errant tests
            // are retried in legacy mode, which sizes batches based on instability.
            // Hence, the instability score is always 0 here.
            final int batchSize = getBatchSizeLimitForInstability(0);
            for (int i = 0; i < testList.size(); i += batchSize) {
                List<TestDescription> subList = testList.subList(i, Math.min(i + batchSize, testList.size()));
                String testCases = generateTestCaseTrie(subList);
                String remoteFileName = remoteCaselistsDir + "dEQP-part" + (i / batchSize + 1) + ".txt";
                if (!pushStringWithRetry(testCases + "\n", remoteFileName)) {
                    CLog.e("Failed to write test cases to " + remoteFileName + " after "
                            + PUSH_STRING_MAX_ATTEMPTS
                            + " attempts. Aborting further caselist pushes for this chunk.");
                    break;
                }
            }
        } else {
            final String testCases = generateTestCaseTrie(batch.getTestBatchTestDescriptionList());
            final String testCaseFilename = APP_DIR + CASE_LIST_FILE_NAME;
            mDevice.executeShellCommand("rm " + testCaseFilename);
            mDevice.executeShellCommand("rm " + APP_DIR + LOG_FILE_NAME);
            if (!pushStringWithRetry(testCases + "\n", testCaseFilename)) {
                throw new RuntimeException("Failed to write test cases to " +
                                           testCaseFilename);
            }
        }
        final int numRemainingInstancesBefore = getNumRemainingInstances();
        Throwable interruptingError = null;


        try {
            executeShellCommandAndReadOutput(runCommand, parser);
        } catch (Throwable ex) {
            interruptingError = ex;
        } finally {
            parser.flush();
        }

        final boolean progressedSinceLastCall =
            getInstanceListener().getCurrentTestId() != null ||
            getNumRemainingInstances() < numRemainingInstancesBefore;

        if (progressedSinceLastCall) {
            mDeviceRecovery.onExecutionProgressed();
        }

        // interrupted either because of ADB or test timeout
        if (interruptingError != null) {

            // AdbComLinkUnresponsiveError means the test has timeout during
            // execution. Device is likely fine, so we won't attempt to recover
            // the device.
            if (interruptingError instanceof AdbComLinkUnresponsiveError) {
                getInstanceListener().abortTest(
                    getInstanceListener().getCurrentTestId(), TIMEOUT_LOG_MESSAGE);
            } else if (interruptingError instanceof AdbComLinkOpenError) {
                mDeviceRecovery.recoverConnectionRefused();
            } else if (interruptingError instanceof AdbComLinkKilledError) {
                mDeviceRecovery.recoverComLinkKilled();
            } else if (interruptingError instanceof RunInterruptedException) {
                // external run interruption request. Terminate immediately.
                throw (RunInterruptedException)interruptingError;
            } else {
                CLog.e(interruptingError);
                throw new RuntimeException(interruptingError);
            }

            // recoverXXX did not throw => recovery succeeded
        } else if (!parser.wasSuccessful()) {
            mDeviceRecovery.recoverComLinkKilled();
            // recoverXXX did not throw => recovery succeeded
        }

        // Progress guarantees.
        if (batch.getTestBatchTestDescriptionList().size() == 1) {
            final TestDescription onlyTest = batch.getTestBatchTestDescriptionList().iterator().next();
            final boolean wasTestExecuted =
                !getInstanceListener().isPendingTestInstance(onlyTest,
                                                          batch.getTestBatchConfig()) &&
                getInstanceListener().getCurrentTestId() == null;
            final boolean wasLinkFailure =
                !parser.wasSuccessful() || interruptingError != null;

            // Link failures can be caused by external events, require at least
            // two observations until bailing.
            if (!wasTestExecuted &&
                (!wasLinkFailure || getTestInstabilityRating(onlyTest) > 0)) {
                recordTestInstability(onlyTest);
                // If we cannot finish the test, mark the case as a crash.
                //
                // If we couldn't even start the test, fail the test instance as
                // non-executable. This is required so that a consistently
                // crashing or non-existent tests will not cause futile
                // (non-terminating) re-execution attempts.
                if (!isParallelMode()) {
                    if (getInstanceListener().getCurrentTestId() != null) {
                        getInstanceListener().abortTest(onlyTest,
                                                     INCOMPLETE_LOG_MESSAGE);
                    } else {
                        getInstanceListener().abortTest(onlyTest,
                                                     NOT_EXECUTABLE_LOG_MESSAGE);
                    }
                }
            } else if (wasTestExecuted) {
                clearTestInstability(onlyTest);
            }
        } else {
            // Analyze results to update test stability ratings. If there is no
            // interrupting test logged, increase instability rating of all
            // remaining tests. If there is a interrupting test logged, increase
            // only its instability rating.
            //
            // A successful run of tests clears instability rating.
            if (getInstanceListener().getCurrentTestId() == null) {
                for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
                    if (getInstanceListener().isPendingTestInstance(
                            test, batch.getTestBatchConfig())) {
                        recordTestInstability(test);
                    } else {
                        clearTestInstability(test);
                    }
                }
            } else {
                final TestDescription currentTest = getInstanceListener().getCurrentTestId();
                recordTestInstability(currentTest);
                for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
                    // \note: isPendingTestInstance is false for
                    // getCurrentTestId. Current ID is considered 'running' and
                    // will be restored to 'pending' in endBatch().
                    if (!test.equals(currentTest) &&
                        !getInstanceListener().isPendingTestInstance(
                            test, batch.getTestBatchConfig())) {
                        clearTestInstability(test);
                    }
                }
            }
        }

        getInstanceListener().endBatch();
    }

    protected String
    getRunConfigDisplayCmdLine(BatchRunConfiguration runConfig) {
        final StringBuilder deqpCmdLine = new StringBuilder();
        if (!runConfig.getGlConfig().isEmpty()) {
            deqpCmdLine.append("--deqp-gl-config-name=");
            deqpCmdLine.append(runConfig.getGlConfig());
        }
        if (!runConfig.getRotation().isEmpty()) {
            if (deqpCmdLine.length() != 0) {
                deqpCmdLine.append(" ");
            }
            deqpCmdLine.append("--deqp-screen-rotation=");
            deqpCmdLine.append(runConfig.getRotation());
        }
        if (!runConfig.getSurfaceType().isEmpty()) {
            if (deqpCmdLine.length() != 0) {
                deqpCmdLine.append(" ");
            }
            deqpCmdLine.append("--deqp-surface-type=");
            deqpCmdLine.append(runConfig.getSurfaceType());
        }
        return deqpCmdLine.toString();
    }

    protected int getNumRemainingInstances() {
        int retVal = 0;
        for (TestDescription testId : mRemainingTests) {
            if (mUnstableTests.contains(testId)) {
                continue;
            }
            // If case is in current working set, sum only not yet executed
            // instances. If case is not in current working set, sum all
            // instances (since they are not yet executed).
            if (getInstanceListener().mPendingResults.containsKey(testId)) {
                retVal += getInstanceListener().mPendingResults.get(testId)
                              .remainingConfigs.size();
            } else {
                retVal += mTestInstances.get(testId).size();
            }
        }
        return retVal;
    }

    /**
     * Checks if this execution has been marked as interrupted and throws if it
     * has.
     */
    protected void checkInterrupted() throws RunInterruptedException {
        // Work around the API. RunUtil::checkInterrupted is private but we can
        // call it indirectly by sleeping a value <= 0.
        mRunUtil.sleep(0);
    }

    /**
     * Pass given batch tests without running it
     */
    private void fakePassTestRunBatch(TestBatch batch) {
        for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
            CLog.d(
                "Marking '%s' invocation in config '%s' as passed without running",
                test.toString(), batch.getTestBatchConfig().getId());
            getInstanceListener().skipTest(test);
        }
    }

    /**
     * Fail given batch tests without running it
     */
    private void fakeFailTestRunBatch(TestBatch batch) {
        for (TestDescription test : batch.getTestBatchTestDescriptionList()) {
            CLog.d(
                "Marking '%s' invocation in config '%s' as failed without running",
                test.toString(), batch.getTestBatchConfig().getId());
            getInstanceListener().abortTest(test, "Required config not supported");
        }
    }

    /**
     * Pass tests without running them
     */
    private void fakePassTests(ITestInvocationListener listener) {
        HashMap<String, Metric> emptyMap = new HashMap<>();
        for (TestDescription test : mTestInstances.keySet()) {
            listener.testStarted(test);
            listener.testEnded(test, emptyMap);
        }

        // Log only once all the skipped tests
        CLog.d(
            "Marking tests '%s', as pass because tests are simply being collected",
            mTestInstances.keySet());
        mRemainingTests.removeAll(mTestInstances.keySet());
    }

    /**
     * Ignoring tests without running them
     */
    private void
    markTestsAsAssumptionFailure(ITestInvocationListener listener) {
        HashMap<String, Metric> emptyMap = new HashMap<>();
        for (TestDescription test : mTestInstances.keySet()) {
            listener.testStarted(test);
            listener.testAssumptionFailure(
                test, ASSUMPTION_FAILURE_DEQP_LEVEL_LOG_MESSAGE);
            listener.testEnded(test, emptyMap);
        }

        // Log only once after all the tests marked as assumption Failure
        CLog.d(
            "Assumption failed for tests '%s' because features are not supported by device",
            mRemainingTests);
        mRemainingTests.removeAll(mTestInstances.keySet());
    }

    /**
     * Ignoring tests without running them
     */
    private void ignoreTests(ITestInvocationListener listener) {
        HashMap<String, Metric> emptyMap = new HashMap<>();
        for (TestDescription test : mTestInstances.keySet()) {
            listener.testStarted(test);
            listener.testIgnored(test);
            listener.testEnded(test, emptyMap);
        }

        // Log only once after all the tests ignored
        CLog.d(
            "Tests '%s', ignored because they are not required by the deqp level",
            mRemainingTests);
        mRemainingTests.removeAll(mTestInstances.keySet());
    }

    /**
     * Check if device supports Vulkan.
     */
    private boolean isSupportedVulkan()
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        final Map<String, Optional<Integer>> features =
            getDeviceFeatures(mDevice);

        for (String feature : features.keySet()) {
            if (feature.startsWith(FEATURE_VULKAN_LEVEL)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Check whether the device's claimed dEQP level is high enough that it
     * should pass the tests in the caselist.
     */
    private boolean claimedDeqpLevelIsRecentEnough()
        throws CapabilityQueryFailureException, DeviceNotAvailableException {
        // A dated Vulkan/OpenGL ES/EGL caselist filename has the form:
        //     {gles2,gles3,gles31,vk,egl}-{main,regressions}-YYYY-MM-DD.txt
        final Matcher matcher = mCaselistFile != null
            ? DATED_CASELIST_PATTERN.matcher(mCaselistFile)
            : null;
        final boolean hasDate = matcher != null && matcher.find();
        final boolean isRegressionList = hasDate && "regressions".equals(matcher.group(1));

        if (mRunRegressionsOnly) {
            if (!isRegressionList) {
                CLog.d("run-regressions-only enabled; skipping non-regression caselist %s",
                       mCaselistFile);
                return false;
            }
            return shouldRunRegressionsList();
        }

        // Curated regression lists require the device to meet 2025+ non-ET eligibility
        // before evaluating any flag or dEQP level checks below.
        if (isRegressionList && !shouldRunRegressionsList()) {
            return false;
        }

        if (mForceDeqpLevel.equals("all")) {
            CLog.d("All deqp levels have been forced for this run");
            return true;
        }

        // Determine whether we need to check the dEQP feature flag for Vulkan
        // or OpenGL ES.
        final String featureName;
        if (isVulkanPackage()) {
            featureName = FEATURE_VULKAN_DEQP_LEVEL;
        } else if (isOpenGlEsPackage() || isEglPackage()) {
            // The OpenGL ES feature flag is used for EGL as well.
            featureName = FEATURE_OPENGLES_DEQP_LEVEL;
        } else {
            throw new AssertionError(
                "Claims about dEQP support should only be checked for Vulkan, OpenGL ES, or EGL "
                + "packages");
        }

        CLog.d("For caselist \"%s\", the dEQP level feature flag is \"%s\".",
               mCaselistFile, featureName);

        if (!hasDate) {
            if (mEnableDeqpDeltaRun) {
                CLog.d("dEQP delta run requires a date in the caselist filename, but none found in %s. Not running tests.", mCaselistFile);
                return false;
            }

            // Enabling the common tests run when baseline is passed in the command as an argument
            if (!mRunSpecificDeqpLevel.isEmpty() && mRunSpecificDeqpLevel.equals("baseline"))
                return true;

            CLog.d(
                "No dEQP level date found in caselist. Running unconditionally.");
            return true;
        }

        final int year = Integer.parseInt(matcher.group(2));
        final int month = Integer.parseInt(matcher.group(3));
        final int day = Integer.parseInt(matcher.group(4));
        CLog.d("Caselist date is %04d-%02d-%02d", year, month, day);

        // As per the documentation for FEATURE_VULKAN_DEQP_LEVEL and
        // FEATURE_OPENGLES_DEQP_LEVEL in android.content.pm.PackageManager, a
        // year is encoded as an integer by devoting bits 31-16 to year, 15-8 to
        // month and 7-0 to day.
        final int minimumLevel = (year << 16) + (month << 8) + day;

        CLog.d("For reference, date -> level mappings are:");
        CLog.d("    2019-03-01 -> 132317953");
        CLog.d("    2020-03-01 -> 132383489");
        CLog.d("    2021-03-01 -> 132449025");
        CLog.d("    2022-03-01 -> 132514561");
        CLog.d("    2023-03-01 -> 132580097");
        CLog.d("    2024-03-01 -> 132645633");
        CLog.d("    2025-03-01 -> 132711169");
        CLog.d("    2026-03-01 -> 132776705");

        CLog.d("Minimum level required to run this caselist is %d",
               minimumLevel);

        if (!mRunSpecificDeqpLevel.isEmpty()) {
            CLog.d("The specific year chosen for run is %s",mRunSpecificDeqpLevel);

            // Disabling yearly test runs when baseline is passed in the command as an argument
            if(mRunSpecificDeqpLevel.equals("baseline"))
                return false;

            int forcedDepqLevel;
            try {
                forcedDepqLevel = Integer.parseInt(mRunSpecificDeqpLevel);
                CLog.d("%d forced as deqp level", forcedDepqLevel);
            } catch (NumberFormatException e) {
                throw new AssertionError(
                    "Deqp Level is not an acceptable numeric value");
            }

            final boolean shouldRunCaselist = forcedDepqLevel == year;
            CLog.d("Running caselist for that specific year? %b", shouldRunCaselist);
            return shouldRunCaselist;
        }

        if (!mForceDeqpLevel.isEmpty()) {
            int forcedDepqLevel;
            try {
                forcedDepqLevel = Integer.parseInt(mForceDeqpLevel);
                CLog.d("%s forced as deqp level");
            } catch (NumberFormatException e) {
                throw new AssertionError(
                    "Deqp Level is not an acceptable numeric value");
            }

            final boolean shouldRunCaselist = forcedDepqLevel >= minimumLevel;

            CLog.d("Running caselist? %b", shouldRunCaselist);
            return shouldRunCaselist;
        }

        // Eligible devices always run regression lists regardless of their claimed dEQP level
        // (including delta runs, since the curated regression list is small).
        if (isRegressionList) {
            return true;
        }

        // GGI devices do not use the claimed level from the frozen /vendor
        // permissions file; instead, use the annual dEQP level of the driver's
        // GGI release.
        final Optional<Integer> ggiLevel = getGgiDeqpLevel();
        if (ggiLevel.isPresent()) {
            final boolean shouldRunCaselist =
                (ggiLevel.get() >= minimumLevel) != mEnableDeqpDeltaRun;
            CLog.d("GGI device: using GGI dEQP level %d. Running caselist? %b",
                   ggiLevel.get(), shouldRunCaselist);
            return shouldRunCaselist;
        }

        // Now look for the feature flag.
        final Map<String, Optional<Integer>> features =
            getDeviceFeatures(mDevice);

        for (String feature : features.keySet()) {
            if (feature.startsWith(featureName)) {
                final Optional<Integer> claimedDeqpLevel =
                    features.get(feature);
                if (!claimedDeqpLevel.isPresent()) {
                    throw new IllegalStateException(
                        "Feature " + featureName +
                        " has no associated version");
                }
                CLog.d("Device level is %d", claimedDeqpLevel.get());

                final boolean shouldRunCaselist =
                    (claimedDeqpLevel.get() >= minimumLevel) != mEnableDeqpDeltaRun;

                // For plan delta-run, above computed shouldRunCaselist is returned immediately as delta-run and deqp-outside-grf are contradictory.
                // If mEnableDeqpOutsideGrf is disabled, shouldRunCaselist is returned at the end of the block.
                if (mEnableDeqpDeltaRun) {
                    CLog.d("Running caselist? %b", shouldRunCaselist);
                    return shouldRunCaselist;
                }

                if (claimedDeqpLevel.get() >= DEQP_LEVEL_B_2025 && mEnableDeqpOutsideGrf) {
                    if(mEnableDeqpOutsideGrfNonHandheld || isHandheld()) {
                        CLog.d("Device dEQP level is >= 2025 and outside GRF flag is enabled. Running all test cases");
                        return true;
                    }
                }

                CLog.d("Running caselist? %b", shouldRunCaselist);
                return shouldRunCaselist;
            }
        }

        CLog.d("Could not find dEQP level feature flag \"%s\".", featureName);

        // A Vulkan dEQP level has been required since R.
        // A GLES/EGL dEQP level has only been required since S.
        // Thus, if the VSR level is <= R and there is no GLES dEQP level, then
        // we can assume a GLES dEQP level of R (2020).
        if (PropertyUtil.getVsrApiLevel(mDevice) <= R_API_LEVEL &&
            FEATURE_OPENGLES_DEQP_LEVEL.equals(featureName)) {
            final int claimedDeqpLevel = DEQP_LEVEL_R_2020;
            CLog.d("Device level is %d due to VSR R", claimedDeqpLevel);
            final boolean shouldRunCaselist = claimedDeqpLevel >= minimumLevel;
            CLog.d("Running caselist? %b", shouldRunCaselist);
            return shouldRunCaselist;
        }

        CLog.d("Running caselist unconditionally");

        return true;
    }

    /**
     * Returns whether the device meets the eligibility criteria for curated regression caselists
     * (e.g. {@code vk-regressions-2026-03-01.txt}).
     *
     * <p>Curated regressions lists run on devices launched in 2025 ({@code 202504}) or later
     * ({@code ro.vendor.api_level >= 202504}, and when set,
     * {@code ro.board.first_api_level >= 202504}), excluding Essential Tier
     * ({@code ro.soc.et=true}) and GRF-renewed chipsets ({@code ro.board.first_api_level > 0}
     * with {@code ro.board.api_level} refreshed {@link #GRF_RENEWAL_YEARS} or more years later).
     * Pre-2025 chipsets that renew GRF retain their original
     * {@code ro.board.first_api_level < 202504} and are excluded. Non-GRF devices (e.g. Pixel)
     * leave {@code ro.board.first_api_level} unset and are evaluated via
     * {@code ro.vendor.api_level}. Eligible A18+ GGI devices naturally satisfy these conditions.
     */
    private boolean shouldRunRegressionsList() throws DeviceNotAvailableException {
        if (mDevice == null) {
            return false;
        }
        if (isBooleanPropertyTrue("ro.soc.et")) {
            CLog.d("Regressions list: Essential Tier chipset (ro.soc.et=true); skipping %s",
                   mCaselistFile);
            return false;
        }
        if (!isLaunched2025OrLater()) {
            CLog.d("Regressions list: device launched before %d; skipping %s",
                   REGRESSIONS_MIN_LAUNCH_API_LEVEL, mCaselistFile);
            return false;
        }
        if (isGrfRenewedChipset()) {
            CLog.d("Regressions list: GRF-renewed chipset; skipping %s", mCaselistFile);
            return false;
        }
        return true;
    }

    /**
     * Returns whether a GRF chipset ({@code ro.board.first_api_level > 0}) has undergone GRF
     * renewal, identified by {@code ro.board.api_level} being at least
     * {@link #GRF_RENEWAL_YEARS} years newer than {@code ro.board.first_api_level}
     * (e.g. {@code 202504} refreshed at {@code 202904}). Non-GRF devices (e.g. Pixel) leave
     * {@code ro.board.first_api_level} unset and return {@code false}.
     */
    private boolean isGrfRenewedChipset() throws DeviceNotAvailableException {
        final int boardFirst = parseIntProperty("ro.board.first_api_level");
        final int boardApi = parseIntProperty("ro.board.api_level");
        if (boardFirst <= 0 || boardApi <= 0) {
            return false;
        }
        CLog.d("Regressions list: GRF renewal check boardFirst=%d boardApi=%d",
               boardFirst, boardApi);
        return (boardApi / 100) - (boardFirst / 100) >= GRF_RENEWAL_YEARS;
    }

    /**
     * Returns whether the device launched in 2025 ({@code 202504}) or later using
     * {@code ro.vendor.api_level} (already in {@code YYYYMM} format for both GRF and non-GRF/Pixel
     * devices) while still rejecting pre-2025 GRF-renewed chipsets whose
     * {@code ro.board.first_api_level} is set and {@code < 202504}.
     */
    private boolean isLaunched2025OrLater() throws DeviceNotAvailableException {
        final int vendorApiLevel = parseIntProperty("ro.vendor.api_level");
        final int boardFirst = parseIntProperty("ro.board.first_api_level");
        CLog.d("Regressions list: vendorApiLevel=%d boardFirst=%d (threshold=%d)",
               vendorApiLevel, boardFirst, REGRESSIONS_MIN_LAUNCH_API_LEVEL);
        if (vendorApiLevel < REGRESSIONS_MIN_LAUNCH_API_LEVEL) {
            return false;
        }
        // If ro.board.first_api_level is set (GRF chipset), still require >= 202504 so
        // pre-2025 chipsets that renew GRF remain excluded.
        if (boardFirst > 0 && boardFirst < REGRESSIONS_MIN_LAUNCH_API_LEVEL) {
            return false;
        }
        return true;
    }

    /**
     * Returns the dEQP level a GGI device must meet, or {@link Optional#empty()} if the device is
     * not a GGI device.
     *
     * <p>A device is a GGI device if it is a handheld device with a non-ET ({@code ro.soc.et})
     * chipset at vendor API level {@code 202704} (Android 18) or later
     * ({@code ro.board.first_api_level} or {@code ro.vendor.api_level}) that declares a valid
     * {@code ro.ggi.first_api_level} in {@code YYYY04} format ({@code >= 202404}, which can
     * predate the chipset, e.g. {@code 202604} for Magni per VSR-5.1-011).
     *
     * <p>The level is derived from the release {@code N} in {@code driverInfo}
     * ({@code ggi-android<N>-YYYY-MM...}), floored at {@code max(OS - 1, GGI launch release)},
     * capped at {@code launch + 3} after the support window ({@code OS > launch + 3}), and mapped
     * to that release's annual dEQP level ({@code (N + 2009)-03-01}).
     */
    private Optional<Integer> getGgiDeqpLevel() throws DeviceNotAvailableException {
        if (!mEnableGgiDeqpLevel || mDevice == null) {
            return Optional.empty();
        }
        final String ggiFirstApiLevelStr = mDevice.getProperty("ro.ggi.first_api_level");
        if (ggiFirstApiLevelStr == null || ggiFirstApiLevelStr.trim().isEmpty()) {
            return Optional.empty();
        }
        final String trimmedGgiFirst = ggiFirstApiLevelStr.trim();
        if (!VENDOR_API_LEVEL_PATTERN.matcher(trimmedGgiFirst).matches()) {
            CLog.w("GGI: invalid ro.ggi.first_api_level '%s'; expected YYYY04",
                   ggiFirstApiLevelStr);
            return Optional.empty();
        }
        final int ggiFirstApiLevel = Integer.parseInt(trimmedGgiFirst);
        if (ggiFirstApiLevel < MIN_VENDOR_API_LEVEL) {
            CLog.w("GGI: ro.ggi.first_api_level %d is below minimum vendor API level %d",
                   ggiFirstApiLevel, MIN_VENDOR_API_LEVEL);
            return Optional.empty();
        }
        if (parseIntProperty("ro.board.first_api_level") < GGI_MIN_API_LEVEL
            && parseIntProperty("ro.vendor.api_level") < GGI_MIN_API_LEVEL) {
            CLog.d("GGI: chipset launched before %d; not a GGI device", GGI_MIN_API_LEVEL);
            return Optional.empty();
        }
        if (isBooleanPropertyTrue("ro.soc.et")) {
            CLog.d("GGI: Essential Tier chipset (ro.soc.et=true); not a GGI device");
            return Optional.empty();
        }
        if (!FeatureUtil.isHandheld(mDevice)) {
            CLog.d("GGI: non-handheld device; not a GGI device");
            return Optional.empty();
        }
        int osRelease = parseOsRelease(mDevice.getProperty("ro.build.version.release"));
        if (osRelease <= 0) {
            final int sdkLevel = parseIntProperty("ro.build.version.sdk");
            if (sdkLevel > GGI_SDK_TO_RELEASE_OFFSET) {
                osRelease = sdkLevel - GGI_SDK_TO_RELEASE_OFFSET;
            }
        }
        if (osRelease <= 0) {
            CLog.w("GGI: cannot determine OS release from ro.build.version.release or "
                   + "ro.build.version.sdk; not applying GGI level");
            return Optional.empty();
        }
        final int ggiLaunchRelease = (ggiFirstApiLevel / 100) - GGI_YEAR_TO_RELEASE_OFFSET;
        // Required release is at least max(OS - 1, GGI launch release);
        // after the support window (OS > launch + 3), it stays at launch + 3.
        int floor = Math.max(osRelease - 1, ggiLaunchRelease);
        if (osRelease > ggiLaunchRelease + GGI_SUPPORT_WINDOW_UPGRADES) {
            floor = ggiLaunchRelease + GGI_SUPPORT_WINDOW_UPGRADES;
        }
        final List<String> driverInfos = getGgiDriverInfos();
        Integer parsedRelease = null;
        for (String driverInfo : driverInfos) {
            if (driverInfo == null) {
                continue;
            }
            final Matcher m = GGI_DRIVER_INFO_PATTERN.matcher(driverInfo.trim());
            if (m.find()) {
                try {
                    final int release = Integer.parseInt(m.group(1));
                    parsedRelease = (parsedRelease == null)
                        ? release
                        : Math.min(parsedRelease, release);
                } catch (NumberFormatException e) {
                    CLog.w("GGI: cannot parse release from driverInfo '%s'", driverInfo);
                }
            } else {
                CLog.w("GGI: driverInfo '%s' does not match the GGI format", driverInfo);
            }
        }
        int ggiRelease;
        if (parsedRelease != null) {
            ggiRelease = parsedRelease;
        } else {
            CLog.w("GGI: no valid GGI driverInfo found in %s; assuming %d", driverInfos, floor);
            ggiRelease = floor;
        }
        if (ggiRelease < floor) {
            CLog.w("GGI: driver release %d is older than required %d; enforcing %d baseline",
                   ggiRelease, floor, floor);
            ggiRelease = floor;
        }
        final int year = ggiRelease + GGI_YEAR_TO_RELEASE_OFFSET;
        final int level = (year << 16) + (3 << 8) + 1;
        CLog.d("GGI: first_api_level=%d driverInfos=%s os=%d -> GGI release %d -> level %d (%04d-03-01)",
               ggiFirstApiLevel, driverInfos, osRelease, ggiRelease, level, year);
        return Optional.of(level);
    }

    private List<String> getGgiDriverInfos() throws DeviceNotAvailableException {
        if (mGgiDriverInfo != null && !mGgiDriverInfo.isEmpty()) {
            return Collections.singletonList(mGgiDriverInfo);
        }
        final String vkJson = mDevice.executeShellCommand("cmd gpu vkjson");
        final Set<String> distinctInfos = new LinkedHashSet<>();
        if (vkJson != null) {
            final Matcher m = VKJSON_DRIVER_INFO_PATTERN.matcher(vkJson);
            while (m.find()) {
                distinctInfos.add(m.group(1));
            }
        }
        return new ArrayList<>(distinctInfos);
    }

    private int parseIntProperty(String name) throws DeviceNotAvailableException {
        final String value = mDevice.getProperty(name);
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private boolean isBooleanPropertyTrue(String name) throws DeviceNotAvailableException {
        final String value = mDevice.getProperty(name);
        if (value == null) {
            return false;
        }
        final String trimmed = value.trim();
        return "true".equalsIgnoreCase(trimmed) || "1".equals(trimmed);
    }

    private static int parseOsRelease(String releaseStr) {
        if (releaseStr == null) {
            return 0;
        }
        final Matcher m = OS_RELEASE_PREFIX_PATTERN.matcher(releaseStr.trim());
        if (!m.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private boolean isHandheld() {
        // There is no PM feature for "handheld"
        if (mDevice != null) {
            try {
                getDeviceFeatures(mDevice);
            } catch (DeviceNotAvailableException | CapabilityQueryFailureException e) {
                CLog.e("Failed to query device features in isHandheld: " + e.getMessage());
                return false;
            }
        }
        return mHasTouchscreen && !mIsTV && !mIsWatch && !mIsAutomotive && !mIsPC;
    }

    /**
     * Check if device supports OpenGL ES version.
     */
    private static boolean isSupportedGles(ITestDevice device,
                                           int requiredMajorVersion,
                                           int requiredMinorVersion)
        throws DeviceNotAvailableException {
        String roOpenglesVersion = device.getProperty("ro.opengles.version");

        if (roOpenglesVersion == null)
            return false;

        int intValue = Integer.parseInt(roOpenglesVersion);

        int majorVersion = ((intValue & 0xffff0000) >> 16);
        int minorVersion = (intValue & 0xffff);

        return (majorVersion > requiredMajorVersion) ||
            (majorVersion == requiredMajorVersion &&
             minorVersion >= requiredMinorVersion);
    }

    /**
     * Query if rendertarget is supported
     */
    private boolean isSupportedGlesRenderConfig(BatchRunConfiguration runConfig)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        // query if configuration is supported
        final StringBuilder configCommandLine =
            new StringBuilder(getRunConfigDisplayCmdLine(runConfig));
        if (configCommandLine.length() != 0) {
            configCommandLine.append(" ");
        }
        configCommandLine.append("--deqp-gl-major-version=");
        configCommandLine.append(getGlesMajorVersion());
        configCommandLine.append(" --deqp-gl-minor-version=");
        configCommandLine.append(getGlesMinorVersion());

        final String commandLine = configCommandLine.toString();

        // check for cached result first
        if (mConfigQuerySupportCache.containsKey(commandLine)) {
            return mConfigQuerySupportCache.get(commandLine);
        }

        final boolean supported =
            queryIsSupportedConfigCommandLine(commandLine);
        mConfigQuerySupportCache.put(commandLine, supported);
        return supported;
    }

    private boolean queryIsSupportedConfigCommandLine(String deqpCommandLine)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        final String instrumentationName =
            "com.drawelements.deqp/com.drawelements.deqp.platformutil.DeqpPlatformCapabilityQueryInstrumentation";
        final String command = String.format(
            "am instrument %s -w -e deqpQueryType renderConfigSupported -e deqpCmdLine \"%s\""
                + " %s",
            AbiUtils.createAbiFlag(mAbi.getName()), deqpCommandLine,
            instrumentationName);

        final PlatformQueryInstrumentationParser parser =
            new PlatformQueryInstrumentationParser();
        mDevice.executeShellCommand(command, parser);
        parser.flush();

        if (parser.wasSuccessful() && parser.getResultCode() == 0 &&
            parser.getResultMap().containsKey("Supported")) {
            if ("Yes".equals(parser.getResultMap().get("Supported"))) {
                return true;
            } else if ("No".equals(parser.getResultMap().get("Supported"))) {
                return false;
            } else {
                CLog.e("Capability query did not return a result");
                throw new CapabilityQueryFailureException();
            }
        } else if (parser.wasSuccessful()) {
            CLog.e("Failed to run capability query. Code: %d, Result: %s",
                   parser.getResultCode(), parser.getResultMap().toString());
            throw new CapabilityQueryFailureException();
        } else {
            CLog.e("Failed to run capability query");
            throw new CapabilityQueryFailureException();
        }
    }

    /**
     * Return feature set supported by the device, mapping integer-valued
     * features to their values
     */
    private Map<String, Optional<Integer>> getDeviceFeatures(ITestDevice device)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        if (mDeviceFeatures == null) {
            mDeviceFeatures = queryDeviceFeatures(device);
            detectDeviceTypes();
        }
        return mDeviceFeatures;
    }

    /**
     * Query feature set supported by the device
     */
    private static Map<String, Optional<Integer>>
    queryDeviceFeatures(ITestDevice device)
        throws DeviceNotAvailableException, CapabilityQueryFailureException {
        // NOTE: Almost identical code in BaseDevicePolicyTest#hasDeviceFeatures
        // TODO: Move this logic to ITestDevice.
        String command = "pm list features";
        String commandOutput = device.executeShellCommand(command);

        // Extract the id of the new user.
        Map<String, Optional<Integer>> availableFeatures = new HashMap<>();
        for (String feature : commandOutput.split("\\s+")) {
            // Each line in the output of the command has the format
            // "feature:{FEATURE_NAME}", optionally followed by
            // "={FEATURE_VERSION}".
            String[] tokens = feature.split(":|=");
            if (tokens.length < 2 || !"feature".equals(tokens[0])) {
                CLog.e("Failed parse features. Unexpect format on line \"%s\"",
                       feature);
                throw new CapabilityQueryFailureException();
            }
            final String featureName = tokens[1];
            Optional<Integer> featureValue = Optional.empty();
            if (tokens.length > 2) {
                try {
                    // Integer.decode, rather than Integer.parseInt, is used
                    // here since some feature versions may be presented in
                    // decimal and others in hexadecimal.
                    featureValue = Optional.of(Integer.decode(tokens[2]));
                } catch (NumberFormatException numberFormatException) {
                    CLog.e(
                        "Failed parse features. Feature value \"%s\" was not an integer on "
                            + "line \"%s\"",
                        tokens[2], feature);
                    throw new CapabilityQueryFailureException();
                }
            }
            availableFeatures.put(featureName, featureValue);
        }
        return availableFeatures;
    }

    private boolean isPortraitClassRotation(String rotation) {
        return BatchRunConfiguration.ROTATION_PORTRAIT.equals(rotation) ||
            BatchRunConfiguration.ROTATION_REVERSE_PORTRAIT.equals(rotation);
    }

    private boolean isLandscapeClassRotation(String rotation) {
        return BatchRunConfiguration.ROTATION_LANDSCAPE.equals(rotation) ||
            BatchRunConfiguration.ROTATION_REVERSE_LANDSCAPE.equals(rotation);
    }

    private void checkRecognizedPackage() {
        if (!isRecognizedPackage()) {
            throw new IllegalStateException(
                "dEQP runner was created with illegal package name");
        }
    }

    private boolean isRecognizedPackage() {
        return "dEQP-EGL".equals(mDeqpPackage) ||
            "dEQP-GLES2".equals(mDeqpPackage) ||
            "dEQP-GLES3".equals(mDeqpPackage) ||
            "dEQP-GLES31".equals(mDeqpPackage) ||
            "dEQP-VK".equals(mDeqpPackage);
    }

    /**
     * Parse EGL nature from package name
     */
    private boolean isEglPackage() {
        checkRecognizedPackage();
        return "dEQP-EGL".equals(mDeqpPackage);
    }

    /**
     * Parse gl nature from package name
     */
    private boolean isOpenGlEsPackage() {
        checkRecognizedPackage();
        return "dEQP-GLES2".equals(mDeqpPackage) ||
            "dEQP-GLES3".equals(mDeqpPackage) ||
            "dEQP-GLES31".equals(mDeqpPackage);
    }

    /**
     * Parse vulkan nature from package name
     */
    private boolean isVulkanPackage() {
        checkRecognizedPackage();
        return "dEQP-VK".equals(mDeqpPackage);
    }

    /**
     * Check GL support (based on package name)
     */
    private boolean isSupportedGles() throws DeviceNotAvailableException {
        return isSupportedGles(mDevice, getGlesMajorVersion(),
                               getGlesMinorVersion());
    }

    /**
     * Get GL major version (based on package name)
     */
    private int getGlesMajorVersion() {
        if ("dEQP-GLES2".equals(mDeqpPackage)) {
            return 2;
        } else if ("dEQP-GLES3".equals(mDeqpPackage)) {
            return 3;
        } else if ("dEQP-GLES31".equals(mDeqpPackage)) {
            return 3;
        } else {
            throw new IllegalStateException(
                "getGlesMajorVersion called for non gles pkg");
        }
    }

    /**
     * Get GL minor version (based on package name)
     */
    private int getGlesMinorVersion() {
        if ("dEQP-GLES2".equals(mDeqpPackage)) {
            return 0;
        } else if ("dEQP-GLES3".equals(mDeqpPackage)) {
            return 0;
        } else if ("dEQP-GLES31".equals(mDeqpPackage)) {
            return 1;
        } else {
            throw new IllegalStateException(
                "getGlesMinorVersion called for non gles pkg");
        }
    }

    protected static List<Pattern> getPatternFilters(List<String> filters) {
        List<Pattern> patterns = new ArrayList<Pattern>();
        for (String filter : filters) {
            if (filter.contains("*")) {
                patterns.add(Pattern.compile(
                    filter.replace(".", "\\.").replace("*", ".*")));
            }
        }
        return patterns;
    }

    protected static Set<String> getNonPatternFilters(List<String> filters) {
        Set<String> nonPatternFilters = new HashSet<String>();
        for (String filter : filters) {
            if (filter.startsWith("#") || filter.isEmpty()) {
                // Skip comments and empty lines
                continue;
            }
            if (!filter.contains("*")) {
                // Deqp usesly only dots for separating between parts of the
                // names Convert last dot to hash if needed.
                if (!filter.contains("#")) {
                    int lastSeparator = filter.lastIndexOf('.');
                    String filterWithHash =
                        filter.substring(0, lastSeparator) + "#" +
                        filter.substring(lastSeparator + 1, filter.length());
                    nonPatternFilters.add(filterWithHash);
                } else {
                    nonPatternFilters.add(filter);
                }
            }
        }
        return nonPatternFilters;
    }

    protected static boolean matchesAny(TestDescription test,
                                      List<Pattern> patterns) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(test.toString()).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Filter tests with the option of filtering by pattern.
     *
     * '*' is 0 or more characters.
     * '.' is interpreted verbatim.
     */
    private static void
    filterTests(Map<TestDescription, Set<BatchRunConfiguration>> tests,
                List<String> includeFilters, List<String> excludeFilters) {
        // We could filter faster by building the test case tree.
        // Let's see if this is fast enough.
        Set<String> includeStrings = getNonPatternFilters(includeFilters);
        Set<String> excludeStrings = getNonPatternFilters(excludeFilters);
        List<Pattern> includePatterns = getPatternFilters(includeFilters);
        List<Pattern> excludePatterns = getPatternFilters(excludeFilters);

        List<TestDescription> testList = new ArrayList<>(tests.keySet());
        for (TestDescription test : testList) {
            if (excludeStrings.contains(test.toString())) {
                tests.remove(test); // remove test if explicitly excluded
                continue;
            }
            boolean includesExist =
                !includeStrings.isEmpty() || !includePatterns.isEmpty();
            boolean testIsIncluded = includeStrings.contains(test.toString()) ||
                                     matchesAny(test, includePatterns);
            if ((includesExist && !testIsIncluded) ||
                matchesAny(test, excludePatterns)) {
                // if this test isn't included and other tests are,
                // or if test matches exclude pattern, exclude test
                tests.remove(test);
            }
        }
    }

    /**
     * Read each line from a file.
     */
    static private void readFile(Collection<String> lines, File file)
        throws FileNotFoundException {
        if (!file.canRead()) {
            CLog.e("Failed to read file '%s'", file.getPath());
            throw new FileNotFoundException();
        }
        try (Reader plainReader = new FileReader(file);
             BufferedReader reader = new BufferedReader(plainReader)) {
            String line = "";
            while ((line = reader.readLine()) != null) {
                // TOOD: Quick check filter
                lines.add(line);
            }
            // Rely on try block to autoclose
        } catch (IOException e) {
            throw new RuntimeException("Failed to read file '" +
                                       file.getPath() + "': " + e.getMessage());
        }
    }

    /**
     * Prints filters into debug log stream, limiting to 20 entries.
     */
    static private void printFilters(List<String> filters) {
        int numPrinted = 0;
        for (String filter : filters) {
            CLog.d("    %s", filter);
            if (++numPrinted == 20) {
                CLog.d("    ... AND %d others", filters.size() - numPrinted);
                break;
            }
        }
    }

    /**
     * Loads tests into mTestInstances based on the options. Assumes
     * that no tests have been loaded for this instance before.
     */
    private void loadTests() {
        if (mTestInstances != null)
            throw new AssertionError("Re-load of tests not supported");

        // Note: This is specifically a LinkedHashMap to guarantee that tests
        // are iterated in the insertion order.
        mTestInstances = new LinkedHashMap<>();

        if (shouldBypassTestExecutionAndReporting()) {
            return;
        }

        List<String> caseListFiles = new ArrayList<>();
        if (mEnableIncrementalDeqp) {
            caseListFiles.addAll(mIncrementalDeqpIncludeFiles);
        } else {
            caseListFiles.add(mCaselistFile);
        }
        try {
            for (String caseListFile : caseListFiles) {
                File testlist = new File(mBuildHelper.getTestsDir(), caseListFile);
                if (!testlist.isFile()) {
                    // Finding file in sub directory if no matching file in the
                    // first layer of testdir.
                    testlist = FileUtil.findFile(mBuildHelper.getTestsDir(), caseListFile);
                    if (testlist == null || !testlist.isFile()) {
                        throw new FileNotFoundException(
                            "Cannot find deqp test list file: " + caseListFile);
                    }
                }
                addTestsToInstancesMap(testlist, mConfigName, mScreenRotation, mSurfaceType,
                                       mConfigRequired, mTestInstances);
            }
        } catch (FileNotFoundException e) {
            throw new RuntimeException("Cannot read deqp test list file. " + e);
        }

        try {
            for (String filterFile : mIncludeFilterFiles) {
                CLog.d("Read include filter file '%s'", filterFile);
                File file = new File(mBuildHelper.getTestsDir(), filterFile);
                if (!file.isFile()) {
                    // Find file in sub directory if no matching file in the
                    // first layer of testdir.
                    file = FileUtil.findFile(mBuildHelper.getTestsDir(),
                                             filterFile);
                    if (file == null || !file.isFile()) {
                        throw new FileNotFoundException(
                            "Cannot find include-filter-file file: " +
                            filterFile);
                    }
                }
                readFile(mIncludeFilters, file);
            }
            for (String filterFile : mExcludeFilterFiles) {
                CLog.d("Read exclude filter file '%s'", filterFile);
                File file = new File(mBuildHelper.getTestsDir(), filterFile);
                if (!file.isFile()) {
                    // Find file in sub directory if no matching file in the
                    // first layer of testdir.
                    file = FileUtil.findFile(mBuildHelper.getTestsDir(),
                                             filterFile);
                    if (file == null || !file.isFile()) {
                        throw new FileNotFoundException(
                            "Cannot find exclude-filter-file file: " +
                            filterFile);
                    }
                }
                readFile(mExcludeFilters, file);
            }
        } catch (FileNotFoundException e) {
            throw new HarnessRuntimeException(
                "Cannot read deqp filter list file." + e,
                TestErrorIdentifier.TEST_ABORTED);
        }

        CLog.d("Include filters:");
        printFilters(mIncludeFilters);
        CLog.d("Exclude filters:");
        printFilters(mExcludeFilters);

        long originalTestCount = mTestInstances.size();
        CLog.i("Num tests before filtering: %d", originalTestCount);
        if ((!mIncludeFilters.isEmpty() || !mExcludeFilters.isEmpty()) &&
            originalTestCount > 0) {
            filterTests(mTestInstances, mIncludeFilters, mExcludeFilters);

            // Update runtime estimation hint.
            if (mRuntimeHint != -1) {
                mRuntimeHint =
                    (mRuntimeHint * mTestInstances.size()) / originalTestCount;
            }
        }
        CLog.i("Num tests after filtering: %d", mTestInstances.size());
        if(mDeqpTestsCountOnly)
        {
            totalCountOfDeqpTests.getAndAdd(mTestInstances.size());
            CLog.w("Number of deqp tests cases for this file %s is %d and the total aggregated count is %d",mCaselistFile, mTestInstances.size(), totalCountOfDeqpTests.get());
        }
    }

    /**
     * Set up the test environment.
     */
    protected void setupTestEnvironment(String testPackageName) throws DeviceNotAvailableException {
        try {
            // Get the system into a known state.
            // Clear ANGLE Global.Settings values
            mDevice.executeShellCommand(
                "settings delete global angle_gl_driver_selection_pkgs");
            mDevice.executeShellCommand(
                "settings delete global angle_gl_driver_selection_values");

            // ANGLE
            if (mAngle.equals(ANGLE_VULKAN)) {
                CLog.i("Configuring ANGLE to use: " + mAngle);
                // Force dEQP to use ANGLE
                mDevice.executeShellCommand(
                    "settings put global angle_gl_driver_selection_pkgs " +
                    testPackageName);
                mDevice.executeShellCommand(
                    "settings put global angle_gl_driver_selection_values angle");
                // Configure ANGLE to use Vulkan
                mDevice.executeShellCommand("setprop debug.angle.backend 2");
            } else if (mAngle.equals(ANGLE_OPENGLES)) {
                CLog.i("Configuring ANGLE to use: " + mAngle);
                // Force dEQP to use ANGLE
                mDevice.executeShellCommand(
                    "settings put global angle_gl_driver_selection_pkgs " +
                    testPackageName);
                mDevice.executeShellCommand(
                    "settings put global angle_gl_driver_selection_values angle");
                // Configure ANGLE to use Vulkan
                mDevice.executeShellCommand("setprop debug.angle.backend 0");
            }
        } catch (DeviceNotAvailableException ex) {
            // chain forward
            CLog.e("Failed to set up ANGLE correctly.");
            throw new DeviceNotAvailableException("Device not available", ex,
                                                  mDevice.getSerialNumber());
        }
    }

    /**
     * Clean up the test environment.
     */
    protected void teardownTestEnvironment() throws DeviceNotAvailableException {
        // ANGLE
        try {
            CLog.i("Cleaning up ANGLE");
            // Stop forcing dEQP to use ANGLE
            mDevice.executeShellCommand(
                "settings delete global angle_gl_driver_selection_pkgs");
            mDevice.executeShellCommand(
                "settings delete global angle_gl_driver_selection_values");
        } catch (DeviceNotAvailableException ex) {
            // chain forward
            CLog.e("Failed to clean up ANGLE correctly.");
            throw new DeviceNotAvailableException("Device not available", ex,
                                                  mDevice.getSerialNumber());
        }
    }

    private String resolveEventReportingMode(String eventReportingMode, boolean isParallel) {
        if (eventReportingMode == null || eventReportingMode.isEmpty()) {
            return isParallel ? REPORTING_MODE_JAVA_LOG_PARSER : REPORTING_MODE_NATIVE_LOG_PARSER;
        }

        if (!REPORTING_MODE_JAVA_LOG_PARSER.equals(eventReportingMode) &&
            !REPORTING_MODE_NATIVE_LOG_PARSER.equals(eventReportingMode)) {
            throw new IllegalArgumentException("Unsupported value for deqp-test-events-reporting-mode: " + eventReportingMode);
        }
        return eventReportingMode;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void run(ITestInvocationListener listener)
        throws DeviceNotAvailableException {
        final HashMap<String, Metric> emptyMap = new HashMap<>();
        // If sharded, split() will load the tests.
        if (mTestInstances == null) {
            loadTests();
        }

        if(mDeqpTestsCountOnly)
        {
            CLog.d("Only counting the test cases");
            return ;
        }

        mRemainingTests = new HashSet<>();
        if (!shouldBypassTestExecutionAndReporting()) {
            mRemainingTests.addAll(mTestInstances.keySet());
        }
        long startTime = System.currentTimeMillis();
        listener.testRunStarted(getId(), mRemainingTests.size());

        try {
            if (mRemainingTests.isEmpty()) {
                CLog.d("No tests to run.");
                return;
            }
            final boolean isSupportedApi =
                (isOpenGlEsPackage() && isSupportedGles()) ||
                (isVulkanPackage() && isSupportedVulkan()) ||
                (!isOpenGlEsPackage() && !isVulkanPackage());
            final boolean deqpLevelIsRecent = claimedDeqpLevelIsRecentEnough();

            if (mCollectTestsOnly) {
                // Pass all tests trivially if:
                // - we are only collecting the names of the tests
                fakePassTests(listener);
            } else if (!isSupportedApi) {
                // Skip tests with "Assumption Failure" when
                // - the relevant API/feature is not supported or
                markTestsAsAssumptionFailure(listener);
            } else if (!deqpLevelIsRecent) {
                // Skip tests with "Ignore" when
                // - the device's deqp level do not claim to pass the tests
                ignoreTests(listener);
            } else if (!mRemainingTests.isEmpty()) {
                getInstanceListener().setSink(listener);
                mDeviceRecovery.setDevice(mDevice);
                setupTestEnvironment(DEQP_ONDEVICE_PKG);
                runTests();
                teardownTestEnvironment();
            }
        } catch (CapabilityQueryFailureException ex) {
            // Platform is not behaving correctly, for example crashing when
            // trying to create a window. Instead of silently failing, signal
            // failure by leaving the rest of the test cases in "NotExecuted"
            // state
            CLog.e("Capability query failed - leaving tests unexecuted.");
        } finally {
            listener.testRunEnded(System.currentTimeMillis() - startTime,
                                  emptyMap);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addIncludeFilter(String filter) {
        mIncludeFilters.add(filter);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addAllIncludeFilters(Set<String> filters) {
        mIncludeFilters.addAll(filters);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<String> getIncludeFilters() {
        return new HashSet<>(mIncludeFilters);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void clearIncludeFilters() {
        mIncludeFilters.clear();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addExcludeFilter(String filter) {
        mExcludeFilters.add(filter);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void addAllExcludeFilters(Set<String> filters) {
        mExcludeFilters.addAll(filters);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Set<String> getExcludeFilters() {
        return new HashSet<>(mExcludeFilters);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void clearExcludeFilters() {
        mExcludeFilters.clear();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void setCollectTestsOnly(boolean collectTests) {
        mCollectTestsOnly = collectTests;
    }

    /**
     * These methods are for testing.
     */
    public void addIncrementalDeqpIncludeTests(Collection<String> tests) {
        mIncrementalDeqpIncludeTests.addAll(tests);
    }

    private static void copyOptions(DeqpTestRunner destination,
                                    DeqpTestRunner source) {
        destination.mUnresponsiveCmdTimeoutMs =
            source.mUnresponsiveCmdTimeoutMs;
        destination.mDeqpPackage = source.mDeqpPackage;
        destination.mConfigName = source.mConfigName;
        destination.mCaselistFile = source.mCaselistFile;
        destination.mScreenRotation = source.mScreenRotation;
        destination.mSurfaceType = source.mSurfaceType;
        destination.mConfigRequired = source.mConfigRequired;
        destination.mIncludeFilters = new ArrayList<>(source.mIncludeFilters);
        destination.mIncludeFilterFiles =
            new ArrayList<>(source.mIncludeFilterFiles);
        destination.mExcludeFilters = new ArrayList<>(source.mExcludeFilters);
        destination.mExcludeFilterFiles =
            new ArrayList<>(source.mExcludeFilterFiles);
        destination.mAbi = source.mAbi;
        destination.mLogData = source.mLogData;
        destination.mEventReportingMode = source.mEventReportingMode;
        destination.mCollectTestsOnly = source.mCollectTestsOnly;
        destination.mAngle = source.mAngle;
        destination.mDisableWatchdog = source.mDisableWatchdog;
        destination.mEnableIncrementalDeqp = source.mEnableIncrementalDeqp;
        destination.mIncrementalDeqpIncludeFiles =
            new ArrayList<>(source.mIncrementalDeqpIncludeFiles);
        destination.mEnableDeqpDeltaRun = source.mEnableDeqpDeltaRun;
        destination.mForceDeqpLevel = source.mForceDeqpLevel;
        destination.mRunSpecificDeqpLevel = source.mRunSpecificDeqpLevel;
        destination.mDeqpTestsCountOnly = source.mDeqpTestsCountOnly;
        destination.mHasTouchscreen = source.mHasTouchscreen;
        destination.mIsTV = source.mIsTV;
        destination.mIsWatch = source.mIsWatch;
        destination.mIsAutomotive = source.mIsAutomotive;
        destination.mIsPC = source.mIsPC;
        destination.mEnableDeqpOutsideGrf = source.mEnableDeqpOutsideGrf;
        destination.mEnableDeqpOutsideGrfNonHandheld = source.mEnableDeqpOutsideGrfNonHandheld;
        destination.mEnableGgiDeqpLevel = source.mEnableGgiDeqpLevel;
        destination.mGgiDriverInfo = source.mGgiDriverInfo;
        destination.mRunRegressionsOnly = source.mRunRegressionsOnly;
        destination.mEnableDeqpParallelRun = source.mEnableDeqpParallelRun;
        destination.mDeqpMaxWorkers = source.mDeqpMaxWorkers;
    }

    /**
     * Helper to update the RuntimeHint of the tests after being sharded.
     */
    private void updateRuntimeHint(long originalSize,
                                   Collection<IRemoteTest> runners) {
        if (originalSize > 0) {
            long fullRuntimeMs = getRuntimeHint();
            for (IRemoteTest remote : runners) {
                DeqpTestRunner runner = (DeqpTestRunner)remote;
                long shardRuntime =
                    (fullRuntimeMs * runner.mTestInstances.size()) /
                    originalSize;
                runner.mRuntimeHint = shardRuntime;
            }
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Splits tests across target devices using progressive batch sizing to balance bulk
     * execution throughput and tail work-stealing.
     *
     * @param shardCountHint The attempted shard count provided by Tradefed.
     * @return A collection of {@link IRemoteTest} shards, or {@code []} if no tests to run.
     */
    @Override
    public Collection<IRemoteTest> split(int shardCountHint) {
        if (mTestInstances != null) {
            throw new AssertionError(
                "Re-splitting or splitting running instance?");
        }
        // \todo [2015-11-23 kalle] If we split to batches at shard level, we
        // could basically get rid of batching. Except that sharding is
        // optional?

        // Assume that tests have not been yet loaded.
        loadTests();

        Collection<IRemoteTest> runners = new ArrayList<>();
        // NOTE: Use linked hash map to keep the insertion order in iteration
        Map<TestDescription, Set<BatchRunConfiguration>> currentSet =
            new LinkedHashMap<>();
        Map<TestDescription, Set<BatchRunConfiguration>> iterationSet =
            this.mTestInstances;

        if (iterationSet.keySet().isEmpty()) {
            CLog.i("Cannot split deqp tests, no tests to run");
            // Omit empty caselists during dEQP test sharding, eliminating dummy invocations
            return new ArrayList<>();
        }

        int totalTests = iterationSet.keySet().size();
        int remainingTests = totalTests;
        int shardIndex = 0;

        CLog.i("==========================================================================");
        CLog.i("SHARDING DEQP PACKAGE: %s (Caselist: %s)", mDeqpPackage, mCaselistFile);
        CLog.i("Total Tests: %d | Shard Count Hint: %d | Parallel Mode: %b | Max Workers: %d",
                totalTests, shardCountHint, mEnableDeqpParallelRun, mDeqpMaxWorkers);
        CLog.i("--------------------------------------------------------------------------");

        // Go through tests and create shards using progressive batch sizing.
        for (TestDescription test : iterationSet.keySet()) {
            currentSet.put(test, iterationSet.get(test));
            int currentLimit = getTaperedBatchLimit(remainingTests, totalTests, shardCountHint);
            if (currentSet.size() >= currentLimit) {
                shardIndex++;
                int remainingAfter = remainingTests - currentSet.size();
                double remainingPct = ((double) remainingAfter / totalTests) * 100.0;
                CLog.i("  [Shard #%d] Size: %d tests | Remaining after: %d (%.1f%%)",
                        shardIndex, currentSet.size(), remainingAfter, remainingPct);
                runners.add(new DeqpTestRunner(this, currentSet));
                remainingTests -= currentSet.size();
                // NOTE: Use linked hash map to keep the insertion order in
                // iteration
                currentSet = new LinkedHashMap<>();
            }
        }
        if (!currentSet.isEmpty()) {
            shardIndex++;
            CLog.i("  [Shard #%d (Tail)] Size: %d tests | Remaining after: 0 (0.0%%)",
                    shardIndex, currentSet.size());
            runners.add(new DeqpTestRunner(this, currentSet));
        }

        // Compute new runtime hints
        updateRuntimeHint(iterationSet.size(), runners);
        CLog.i("--------------------------------------------------------------------------");
        CLog.i("Successfully split %s into %d total shards.", mCaselistFile, runners.size());
        CLog.i("==========================================================================");
        return runners;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Default overload for {@link IShardableTest#split()}. Delegates to {@code split(1)}
     * (single-device baseline) primarily for unit tests and interface compliance, as production
     * Tradefed invocations call {@link #split(int)} directly.
     *
     * @return A collection of {@link IRemoteTest} shards for single-device execution.
     */
    @Override
    public Collection<IRemoteTest> split() {
        return split(1);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public long getRuntimeHint() {
        if (mRuntimeHint != -1) {
            return mRuntimeHint;
        }
        if (mTestInstances == null) {
            loadTests();
        }
        // Tests normally take something like ~100ms. Some take a
        // second. Let's guess 200ms per test.
        return 200L * mTestInstances.size();
    }

    // This helper specifically identifies TV, Watch, Automotive, and PC types based on the presence of hardware features.
    private void detectDeviceTypes() {
        mHasTouchscreen = mDeviceFeatures.containsKey(FEATURE_TOUCHSCREEN);
        mIsTV = mDeviceFeatures.containsKey(FEATURE_LEANBACK);
        mIsWatch = mDeviceFeatures.containsKey(FEATURE_WATCH);
        mIsAutomotive = mDeviceFeatures.containsKey(FEATURE_AUTOMOTIVE);
        mIsPC = mDeviceFeatures.containsKey(FEATURE_PC);
    }

    private boolean isParallelMode() {
        return mEnableDeqpParallelRun && isHandheld() && !mRunInLegacyMode;
    }

}

