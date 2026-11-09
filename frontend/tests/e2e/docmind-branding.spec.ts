import process from 'node:process';
import { expect, test } from '@playwright/test';

const baseUrl = process.env.DOCMIND_BASE_URL || 'http://127.0.0.1:9527';
const password = process.env.DOCMIND_TEST_PASSWORD;

test.setTimeout(180_000);
test.use({ viewport: { width: 1440, height: 960 } });

test('DocMind login and registration use the personal knowledge-base identity', async ({ page }) => {
  await page.goto(`${baseUrl}/#/login`, { waitUntil: 'domcontentloaded', timeout: 120_000 });
  await expect(page.locator('.story-brand')).toHaveText('DocMind', { timeout: 120_000 });
  await expect(page).toHaveTitle(/DocMind — 个人知识库助手/);
  await expect(page.locator('.story-description')).toContainText('学习笔记与已读论文');
  await expect(page.locator('body')).not.toContainText(/DocPilot|团队知识库助手|派聪明/);
  await page.getByRole('button', { name: '注册账号', exact: true }).click();
  await expect(page.locator('.invite-side-kicker')).toHaveText('账号邀请');
  await expect(page.locator('.invite-side-steps')).toContainText('登录 DocMind');
});

test('DocMind login fits a mobile viewport', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`${baseUrl}/#/login`, { waitUntil: 'domcontentloaded', timeout: 120_000 });
  await expect(page.locator('.login-card-brand')).toHaveText('DocMind', { timeout: 120_000 });
  const hasOverflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
  expect(hasOverflow).toBe(false);
});

test('authenticated chat and document dialogs use DocMind without model calls', async ({ page }) => {
  test.skip(!password, 'Set DOCMIND_TEST_PASSWORD to test a real local account; credentials are never stored here.');
  await page.goto(`${baseUrl}/#/login`, { waitUntil: 'domcontentloaded', timeout: 120_000 });
  await page
    .locator('input:not([type="password"])')
    .first()
    .fill(process.env.DOCMIND_TEST_USERNAME || 'admin');
  await page.locator('input[type="password"]').fill(password!);
  await page.getByRole('button', { name: '登录账号', exact: true }).click();
  await page.waitForURL('**/#/chat', { timeout: 120_000 });
  await expect(page.locator('.brand-lockup')).toContainText('DocMind');
  await expect(page.locator('.brand-copy')).toContainText('个人知识库助手');
  await expect(page.locator('textarea')).toHaveAttribute('placeholder', /向 DocMind 提问/);

  await page.goto(`${baseUrl}/#/knowledge-base`, { waitUntil: 'domcontentloaded' });
  await expect(page.locator('.workspace-kicker')).toHaveText('个人知识空间');
  await expect(page.getByRole('heading', { name: '文档库', exact: true })).toBeVisible();
  await page.getByRole('button', { name: '检索文档', exact: true }).click();
  await expect(page.getByText('检索知识库文档', { exact: true })).toBeVisible();
  await page.keyboard.press('Escape');
  await page.getByRole('button', { name: '上传文档', exact: true }).first().click();
  await expect(page.getByText('上传知识库文档', { exact: true })).toBeVisible();
  await expect(page.locator('.workspace-heading')).not.toContainText(/DocPilot|团队知识库助手|派聪明/);
});
