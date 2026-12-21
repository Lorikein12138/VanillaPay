import { createMemoryHistory, RouterProvider } from '@tanstack/react-router'
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { http, HttpResponse } from 'msw'
import { setupServer } from 'msw/node'
import { StrictMode } from 'react'
import { afterAll, afterEach, beforeAll, expect, it, vi } from 'vitest'
import type { components } from '@/api/schema'
import { AppProviders, createQueryClient } from '@/app/providers'
import { createAppRouter } from '@/app/router'
import { createI18n, type Language } from '@/lib/i18n'
import { publicConfigQuery, refreshPublicConfig } from '@/lib/public-config'
import { defaultPublicConfig, publicConfigHandler } from '../public-config-fixture'

type Config = components['schemas']['PublicConfig']
const endpoint = '*/api/v1/public/config'
const server = setupServer(http.get('*/api/v1/merchant/me', () => new HttpResponse(null, { status: 401 })), publicConfigHandler)
const defaultTitle = '用自己的收款码，收得清清楚楚'
const sandbox = 'allow-scripts allow-forms allow-popups allow-popups-to-escape-sandbox allow-top-navigation-by-user-activation'
beforeAll(() => server.listen({ onUnhandledFrame: 'error' }))
afterEach(() => {
  server.resetHandlers()
  vi.unstubAllGlobals()
})
afterAll(() => server.close())

function mount(path = '/', language: Language = 'zh-CN') {
  const router = createAppRouter({ history: createMemoryHistory({ initialEntries: [path] }) })
  const client = createQueryClient()
  const view = render(
    <StrictMode>
      <AppProviders i18n={createI18n(language)} queryClient={client}>
        <RouterProvider router={router} context={{ queryClient: client }} />
      </AppProviders>
    </StrictMode>,
  )
  return { ...view, router }
}

function mockConfig(config: Partial<Config>) {
  server.use(http.get(endpoint, () => HttpResponse.json({ data: { ...defaultPublicConfig, ...config } })))
}

it('uses one config request for the home brand, both logos, footer, and document title', async () => {
  let requests = 0
  server.use(http.get(endpoint, () => {
    requests += 1
    return HttpResponse.json({ data: { ...defaultPublicConfig, site_name: '星河支付', logo_url: '/media/test-logo' } })
  }))
  mount()
  const brand = await screen.findByRole('link', { name: '星河支付 首页' })
  const logo = within(brand).getByRole('img', { name: '星河支付' })
  expect(logo).toHaveAttribute('src', '/media/test-logo')
  expect(logo).toHaveClass('size-7', 'object-contain')
  expect(within(screen.getByRole('contentinfo')).getByRole('img', { name: '星河支付' })).toHaveClass('size-5')
  expect(document.title).toBe('星河支付')
  expect(requests).toBe(1)
  fireEvent.error(logo)
  expect(within(brand).queryByRole('img')).not.toBeInTheDocument()
  expect(brand.querySelector('svg')).toBeInTheDocument()
})

it('falls back to the default name and mark when settings are empty', async () => {
  mockConfig({ site_name: '  ', logo_url: '', footer: null })
  mount()
  const brand = await screen.findByRole('link', { name: 'VanillaPay 首页' })
  expect(brand.querySelector('svg')).toBeInTheDocument()
  expect(within(brand).queryByRole('img')).not.toBeInTheDocument()
  const footer = within(screen.getByRole('contentinfo'))
  expect(footer.getByText('VanillaPay')).toBeVisible()
  expect(footer.queryByRole('list')).not.toBeInTheDocument()
  expect(footer.getAllByRole('link').map((link) => link.getAttribute('href'))).toEqual(['/legal/terms', '/legal/privacy'])
  expect(document.title).toBe('VanillaPay')
})

it('renders translated footer labels, descriptions and safe links in backend order', async () => {
  const item = (id: string, zh_CN: string, en: string, url: string | null, text = { zh_CN: '', en: '' }) => ({
    id, label: { zh_CN, en }, url, text, sort: 0, enabled: true,
  })
  mockConfig({ footer: [
    item('help', '帮助中心', '', 'https://example.test/help', { zh_CN: '服务时间', en: ' <b>Service hours</b> ' }),
    item('status', '平台状态', 'Service status', 'http://example.test/status'),
    item('mail', '联系我们', 'Email support', 'mailto:help@example.test'),
    item('notice', '维护安排', 'Maintenance', null, { zh_CN: '周日上午', en: '' }),
    item('unsafe', '无效链接', 'Invalid link', 'javascript:alert(1)'),
  ] })
  mount('/?lang=en', 'en')
  const footer = within(await screen.findByRole('contentinfo'))
  expect(footer.getAllByRole('listitem').map((entry) => entry.textContent)).toEqual([
    '帮助中心 <b>Service hours</b> ', 'Service status', 'Email support', 'Maintenance周日上午', 'Invalid link',
  ])
  for (const [label, href] of [['帮助中心', 'https://example.test/help'], ['Service status', 'http://example.test/status']] as const) {
    const link = footer.getByRole('link', { name: label })
    expect(link).toHaveAttribute('href', href)
    expect(link).toHaveAttribute('target', '_blank')
    expect(link).toHaveAttribute('rel', 'noopener noreferrer')
  }
  const mail = footer.getByRole('link', { name: 'Email support' })
  expect(mail).toHaveAttribute('href', 'mailto:help@example.test')
  expect(mail).not.toHaveAttribute('target')
  expect(mail).not.toHaveAttribute('rel')
  expect(footer.queryByRole('link', { name: /Maintenance|Invalid link/ })).not.toBeInTheDocument()
  expect(footer.getByText('<b>Service hours</b>')).toBeVisible()
})

it('preserves the original English footer description', async () => {
  const en = '\n  First line\nSecond line\n  '
  mockConfig({ footer: [{
    id: 'support', label: { zh_CN: '客服', en: 'Support' }, url: null, enabled: true, sort: 0,
    text: { zh_CN: '中文说明', en },
  }] })
  mount('/?lang=en', 'en')
  const footer = within(await screen.findByRole('contentinfo'))
  expect(footer.getByText('First line Second line', { selector: 'p' }).textContent).toBe(en)
})

it.each(['', ' \n\t '])('falls back to Chinese when the English footer description is blank (%j)', async (en) => {
  mockConfig({ footer: [{
    id: 'support', label: { zh_CN: '客服', en: 'Support' }, url: null, enabled: true, sort: 0,
    text: { zh_CN: '第一行\n第二行', en },
  }] })
  mount('/?lang=en', 'en')
  const footer = within(await screen.findByRole('contentinfo'))
  const description = footer.getByText('第一行 第二行')
  expect(description).toHaveTextContent('第一行\n第二行', { normalizeWhitespace: false })
  expect(description).toHaveClass('whitespace-pre-wrap')
})

it('shows only a loading state until config resolves, then displays HTML in the exact sandbox', async () => {
  const html = '<h1 id="custom-home">Custom home</h1><script>void 0</script>'
  let release!: () => void
  const pending = new Promise<void>((resolve) => { release = resolve })
  server.use(http.get(endpoint, async () => {
    await pending
    return HttpResponse.json({ data: {
      ...defaultPublicConfig, site_name: '星河支付', home: { mode: 'html', html, url: null },
    } })
  }))
  mount()
  try {
    expect(await screen.findByRole('status')).toBeVisible()
    expect(screen.queryByText(defaultTitle)).not.toBeInTheDocument()
    expect(screen.queryByRole('banner')).not.toBeInTheDocument()
    expect(screen.queryByRole('contentinfo')).not.toBeInTheDocument()
  } finally { release() }
  const frame = await screen.findByTitle('星河支付')
  expect(frame.tagName).toBe('IFRAME')
  expect(frame).toHaveAttribute('srcdoc', html)
  expect(frame).toHaveAttribute('sandbox', sandbox)
  expect(document.querySelector('#custom-home')).not.toBeInTheDocument()
  expect(screen.getByRole('banner')).toBeVisible()
  expect(screen.queryByRole('contentinfo')).not.toBeInTheDocument()
})

it.each([
  ['https://example.test/landing?lang=en', 'https://example.test/landing?lang=en'],
  ['/login', 'https://vanillapay.test/login'],
])('replaces the location once and offers a manual link for %s', async (target, destination) => {
  mockConfig({ home: { mode: 'url', html: null, url: target } })
  const replace = vi.fn()
  vi.stubGlobal('location', { ...location, href: 'https://vanillapay.test/', origin: 'https://vanillapay.test', replace })
  mount()
  expect(await screen.findByRole('link', { name: '如未自动跳转，请点击继续' })).toHaveAttribute('href', destination)
  expect(screen.getByRole('status')).toHaveTextContent('正在跳转')
  await waitFor(() => expect(replace).toHaveBeenCalledExactlyOnceWith(destination))
  expect(screen.queryByText(defaultTitle)).not.toBeInTheDocument()
})

it.each(['/', '/?a=1', '/index.html', '/index.html///?a=1', 'https://vanillapay.test///?a=1'])(
  'shows the default home and footer without navigating to %s', async (url) => {
    mockConfig({ home: { mode: 'url', html: null, url } })
    const replace = vi.fn()
    vi.stubGlobal('location', { ...location, href: 'https://vanillapay.test/', origin: 'https://vanillapay.test', replace })
    mount()
    expect(await screen.findByRole('heading', { name: defaultTitle })).toBeVisible()
    expect(screen.getByRole('contentinfo')).toBeVisible()
    expect(screen.queryByRole('link', { name: '如未自动跳转，请点击继续' })).not.toBeInTheDocument()
    expect(replace).not.toHaveBeenCalled()
  },
)

it.each(['http://example.test/', 'javascript:alert(1)', '//example.test/', 'https://'])('shows the default home for %s', async (url) => {
  mockConfig({ home: { mode: 'url', html: null, url } })
  mount()
  expect(await screen.findByRole('heading', { name: defaultTitle })).toBeVisible()
  expect(screen.queryByRole('link', { name: '如未自动跳转，请点击继续' })).not.toBeInTheDocument()
})

it('shows the default home and footer when config fails', async () => {
  server.use(http.get(endpoint, () => new HttpResponse(null, { status: 503 })))
  mount()
  expect(await screen.findByRole('heading', { name: defaultTitle })).toBeVisible()
  expect(within(screen.getByRole('contentinfo')).getByText('VanillaPay')).toBeVisible()
})

it('discards a cached snapshot when the forced read fails without an active observer', async () => {
  const client = createQueryClient()
  client.setQueryData(publicConfigQuery.queryKey, { ...defaultPublicConfig, site_name: 'Before the write' })
  server.use(http.get(endpoint, () => new HttpResponse(null, { status: 503 })))

  await expect(refreshPublicConfig(client)).rejects.toMatchObject({ status: 503 })
  expect(client.getQueryData(publicConfigQuery.queryKey)).toBeUndefined()

  mockConfig({ site_name: 'After the write' })
  await expect(refreshPublicConfig(client)).resolves.toMatchObject({ site_name: 'After the write' })
  expect(client.getQueryData(publicConfigQuery.queryKey)).toMatchObject({ site_name: 'After the write' })
})

it('uses the public URL language and preserves server SEO while clearing it on private navigation', async () => {
  document.head.insertAdjacentHTML('beforeend', '<title data-seo>English SEO</title><link data-seo rel="canonical" href="https://pay.example.test/?lang=en"><meta data-seo name="description" content="Server description">')
  document.documentElement.setAttribute('data-seo-language', 'true')
  try {
    const { router, unmount } = mount('/?lang=en', 'zh-CN')
    expect(await screen.findByRole('heading', { name: 'Collect with your own payment codes, and know exactly what arrived' })).toBeVisible()
    expect(document.querySelector('title[data-seo]')?.textContent).toBe('English SEO')
    expect(document.querySelector('link[rel=canonical]')).toHaveAttribute('href', 'https://pay.example.test/?lang=en')
    await router.navigate({ to: '/login' })
    await waitFor(() => expect(document.querySelector('link[rel=canonical]')).toBeNull())
    expect(document.querySelector('meta[name=robots]')).toHaveAttribute('content', 'noindex, nofollow')
    router.history.back()
    expect(await screen.findByRole('heading', { name: 'Collect with your own payment codes, and know exactly what arrived' })).toBeVisible()
    expect(document.querySelector('link[rel=canonical]')).toHaveAttribute('href', 'https://pay.example.test/?lang=en')
    unmount()
  } finally {
    document.querySelectorAll('[data-seo]').forEach((tag) => tag.remove())
    document.documentElement.removeAttribute('data-seo-language')
  }
})
