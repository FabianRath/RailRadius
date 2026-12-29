// Starts the backend on the offline mini profile (scripts/mini-data.sh, engine built by scripts/engine.sh) unless one
// already runs on the port, then drives the page in Chromium. Firefox and WebKit stay a manual check (decisions.md).
import { defineConfig, devices } from '@playwright/test';

const PORT = 8080;
// The first start parses the zips and builds the browser engine's files
const SERVER_START_TIMEOUT_MS = 180_000;

export default defineConfig({
    testDir: '.',
    timeout: 60_000,
    forbidOnly: !!process.env.CI,
    // A failed test runs again only to record its trace, which slows every test down; the run fails all the same
    retries: 1,
    failOnFlakyTests: true,
    // One worker: drawing the map takes all processors. Each test stands alone, so that CI can split them (--shard)
    fullyParallel: true,
    workers: 1,
    reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : 'list',
    use: {
        baseURL: `http://localhost:${PORT}`,
        locale: 'en-GB',
        trace: 'on-first-retry'
    },
    projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
    webServer: {
        // spring-boot:run would compile the backend's tests first, which this test runs none of
        command: 'mvn -q -f backend/pom.xml spring-boot:run -Dspring-boot.run.profiles=mini '
            + '-Dspring-boot.run.jvmArguments=-Xmx1g -Dmaven.test.skip=true',
        cwd: '..',
        url: `http://localhost:${PORT}/api/health`,
        reuseExistingServer: !process.env.CI,
        timeout: SERVER_START_TIMEOUT_MS,
        stdout: 'ignore',
        stderr: 'pipe'
    }
});
