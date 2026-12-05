# Optional browser regression tests

Node/Playwright are development tools only; Python/runtime clients do not require them. In this directory run npm ci and npx playwright install chromium, then node browser-host.cjs. Run from an isolated test environment; the tool creates temporary data and ephemeral loopback listeners, exercises the full public/client suite and host dashboard, then stops the fixture. Credentials pass through private process pipes/environment only and are not printed or persisted. Screenshots are synthetic, use a stopped host dashboard, and remain under ignored build/browser-results. No OS clipboard contents are read/written; fallback/synthetic paste branches are tested.

For a separately started test host use LOCALSHARE_URL and LOCALSHARE_PIN environment variables with node browser-smoke.cjs. Do not commit credentials. This checks Chromium, not physical iPhone/Safari/Firefox or real Wi-Fi speed.

The fixture uses the project .deps bootstrap, not .venv. Run start.cmd or sh start.sh once before browser checks. Set LOCALSHARE_TEST_PYTHON to select a compatible interpreter when it is not the default python/python3. Keep this value local; no interpreter path is shipped.

Direct LAN owner browser checks: node ../tests/test_lan_portal_browser.cjs from tools/, using the same prepared Python. The fixture uses ephemeral loopback listeners and private process IPC; it never publishes a real owner link in test output. This is not a physical LAN or native Linux test.

The LAN check closes and relaunches an actual Chromium process using a private temporary profile, then restarts the fixture server against the same workspace and returns via the bare server URL. Its temporary cookie profile is removed after the test. No production browser profile or clipboard is used.
