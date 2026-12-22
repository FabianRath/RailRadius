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
    retries: 0,
    workers: 1,
    reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : 'list',
    use: {
        baseURL: `http://localhost:${PORT}`,
        locale: 'en-GB',
        trace: 'retain-on-failure'
    },
    projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
    webServer: {
        command: 'mvn -q -f backend/pom.xml spring-boot:run -Dspring-boot.run.profiles=mini '
            + '-Dspring-boot.run.jvmArguments=-Xmx1g',
        cwd: '..',
        url: `http://localhost:${PORT}/api/health`,
        reuseExistingServer: !process.env.CI,
        timeout: SERVER_START_TIMEOUT_MS,
        stdout: 'ignore',
        stderr: 'pipe'
    }
});
