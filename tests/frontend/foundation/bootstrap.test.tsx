import { http, HttpResponse } from 'msw'
import { chooseMenu } from '../portal-controls'
import { createMemoryHistory, RouterProvider } from '@tanstack/react-router'
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { setupServer } from 'msw/node'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { AppProviders, createQueryClient } from '@/app/providers'
import { createAppRouter } from '@/app/router'
import { createI18n } from '@/lib/i18n'
import { initTheme } from '@/lib/theme'
import { publicConfigHandler } from '../public-config-fixture'

const server = setupServer(publicConfigHandler, http.get('*/api/v1/merchant/me', () => new HttpResponse(null, { status: 401 })))
beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
afterAll(() => server.close())

const zhTitle = '用自己的收款码，收得清清楚楚'
const enTitle = 'Collect with your own payment codes, and know exactly what arrived'

function renderApp(path = '/') {
  initTheme()
  const i18n = createI18n()
  const router = createAppRouter({ history: createMemoryHistory({ initialEntries: [path] }) })
  const client = createQueryClient()
  const view = render(
    <AppProviders i18n={i18n} queryClient={client}>
      <RouterProvider router={router} context={{ queryClient: client }} />
    </AppProviders>,
  )
  return { router, view }
}

describe('foundation bootstrap', () => {
  it.each([
    ['lang=en&lang=zh-CN', 'en', 'en'],
    ['lang=zh-CN&lang=en', 'zh-CN', 'zh-CN'],
    ['lang=%22en%22', '"en"', 'zh-CN'],
    ['lang=EN', 'EN', 'zh-CN'],
    ['lang=%65n', 'en', 'en'],
    ['lang=&lang=en', '', 'zh-CN'],
    ['lang=%ZZ&lang=en', 'en', 'en'],
    ['lang=en;foo=1&lang=en', 'en', 'en'],
    ['lang=zh-CN;foo=1&lang=en', 'en', 'en'],
    ['lang=en;foo=1', null, 'zh-CN'],
    ['lang=%FF&lang=en', '\uFFFD', 'zh-CN'],
  ] as const)('preserves the first valid lang value in %s', async (search, first, language) => {
    const { router } = renderApp('/?' + search + '&query=001&merchant_id=9223372036854775807&limit=12')
    expect(await screen.findByRole('heading', { name: language === 'en' ? enTitle : zhTitle })).toBeVisible()
    expect(document.documentElement.lang).toBe(language)
    expect(router.state.location.search.lang ?? null).toBe(first)
    expect(new URLSearchParams(router.state.location.searchStr).get('lang')).toBe(first)
    expect(router.state.location.search).toMatchObject({ query: '001', merchant_id: '9223372036854775807', limit: 12 })
  })

  it('does not interpret a literal question mark in the lang key as the query delimiter', async () => {
    const { router } = renderApp('/??lang=en')
    expect(await screen.findByRole('heading', { name: zhTitle })).toBeVisible()
    expect(router.state.location.search.lang).toBeUndefined()
  })

  it('renders the lazy home page in zh-CN with language and theme controls', async () => {
    const user = userEvent.setup()
    renderApp('/')

    expect(await screen.findByRole('heading', { level: 1, name: zhTitle })).toBeVisible()
    expect(document.documentElement.lang).toBe('zh-CN')
    expect(screen.getByRole('button', { name: '语言' })).toBeVisible()

    await user.click(screen.getByRole('button', { name: '主题' }))
    const theme = screen.getByRole('menu')
    expect(within(theme).getByRole('menuitemradio', { name: '跟随系统' })).toHaveAttribute('aria-checked', 'true')
    expect(within(theme).getByRole('menuitemradio', { name: '浅色' })).toHaveAttribute('aria-checked', 'false')
    expect(within(theme).getByRole('menuitemradio', { name: '深色' })).toHaveAttribute('aria-checked', 'false')
    expect(document.documentElement).not.toHaveAttribute('data-theme')
  })

  it('switches the public language URL and persists the preference for private pages', async () => {
    const user = userEvent.setup()
    const { router, view } = renderApp('/')
    await screen.findByRole('heading', { level: 1, name: zhTitle })

    await chooseMenu(user, '语言', 'English')

    expect(await screen.findByRole('heading', { level: 1, name: enTitle })).toBeVisible()
    expect(screen.getByRole('button', { name: 'Theme' })).toBeVisible()
    expect(document.documentElement.lang).toBe('en')
    expect(localStorage.getItem('vp-language')).toBe('en')
    expect(router.state.location.pathname).toBe('/')
    expect(router.state.location.search).toEqual({ lang: 'en' })

    view.unmount()
    renderApp('/?lang=en')
    expect(await screen.findByRole('heading', { level: 1, name: enTitle })).toBeVisible()
    expect(screen.getByRole('button', { name: 'Language' })).toBeVisible()
    expect(document.documentElement.lang).toBe('en')
  })

  it('applies and persists the three theme modes', async () => {
    const user = userEvent.setup()
    renderApp('/')
    await screen.findByRole('heading', { level: 1, name: zhTitle })
    await chooseMenu(user, '主题', '深色')
    expect(document.documentElement).toHaveAttribute('data-theme', 'dark')
    expect(localStorage.getItem('vp-theme')).toBe('dark')
    expect(screen.getByRole('button', { name: '主题' })).toHaveAttribute('data-value', 'dark')

    await chooseMenu(user, '主题', '浅色')
    expect(document.documentElement).toHaveAttribute('data-theme', 'light')
    expect(localStorage.getItem('vp-theme')).toBe('light')

    await chooseMenu(user, '主题', '跟随系统')
    expect(document.documentElement).not.toHaveAttribute('data-theme')
    expect(localStorage.getItem('vp-theme')).toBe('system')
  })

  it('shows the 404 UI for unknown paths without changing the URL', async () => {
    const user = userEvent.setup()
    const { router } = renderApp('/no-such-page')

    expect(await screen.findByRole('heading', { level: 1, name: '页面不存在' })).toBeVisible()
    expect(router.state.location.pathname).toBe('/no-such-page')
    expect(screen.getByRole('button', { name: '语言' })).toBeVisible()
    expect(screen.getByRole('button', { name: '主题' })).toBeVisible()

    await user.click(screen.getByRole('link', { name: '返回首页' }))
    expect(await screen.findByRole('heading', { level: 1, name: zhTitle })).toBeVisible()
    expect(router.state.location.pathname).toBe('/')
  })
})
