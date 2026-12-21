import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useLocation } from '@tanstack/react-router'
import { useQuery } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { LogoMark } from '@/components/Logo'
import { publicConfigQuery, usePublicConfig } from '@/lib/public-config'
import { cn } from '@/lib/utils'
import { publicPageLanguage, readStoredLanguage } from '@/lib/i18n'

export function useSiteBrand() {
  const { t } = useTranslation()
  const { data } = usePublicConfig()
  return { name: data?.site_name.trim() || t('common.brand'), logoUrl: data?.logo_url }
}

export function SiteTitle({ checkout = false }: { checkout?: boolean }) {
  const { i18n, t } = useTranslation()
  const { data } = useQuery({ ...publicConfigQuery, enabled: !checkout })
  const name = checkout ? t('common.brand') : data?.site_name.trim() || t('common.brand')
  const location = useLocation()
  const language = publicPageLanguage(location.pathname, location.searchStr)
  const previousLanguage = useRef(language)
  const [source] = useState(() => ({
    path: location.pathname,
    language,
    tags: document.documentElement.hasAttribute('data-seo-language')
      ? Array.from(document.head.querySelectorAll('[data-seo]'), (tag) => tag.cloneNode(true))
      : [],
    server: !!document.querySelector('title[data-seo]'),
  }))

  useLayoutEffect(() => {
    if (language) {
      if (i18n.resolvedLanguage !== language) void i18n.changeLanguage(language)
    } else if (previousLanguage.current) {
      void i18n.changeLanguage(readStoredLanguage())
    }
    previousLanguage.current = language
  }, [i18n, language])

  useLayoutEffect(() => {
    const sameDocument = language && source.tags.length && source.path === location.pathname && source.language === language
    document.head.querySelectorAll('[data-seo]').forEach((tag) => tag.remove())
    if (sameDocument) {
      document.head.querySelector('title')?.remove()
      document.head.append(...source.tags.map((tag) => tag.cloneNode(true)))
      document.documentElement.setAttribute('data-seo-language', 'true')
      return
    }
    document.documentElement.removeAttribute('data-seo-language')
    const locale = language === 'en' ? 'en' : 'zh_CN'
    const title = language && location.pathname === '/'
      ? data?.seo?.title[locale] || name
      : language && location.pathname.startsWith('/legal/')
        ? t(location.pathname.endsWith('/terms') ? 'polish.termsOfService' : 'polish.privacyPolicy', { lng: language }) + ' · ' + name
        : name
    document.title = title
    if (source.server) document.head.querySelector('title')?.setAttribute('data-seo', '')
    if (!language) {
      const robots = document.createElement('meta')
      robots.setAttribute('data-seo', '')
      robots.name = 'robots'
      robots.content = 'noindex, nofollow'
      document.head.append(robots)
    }
  }, [source, location.pathname, language, name, data?.seo, t])
  return null
}

export function SiteIcons() {
  const { data } = usePublicConfig()
  const favicon = data?.favicon_url
  useEffect(() => {
    if (!favicon?.startsWith('/favicon.ico?')) return
    const query = new URL(favicon, window.location.origin).search
    document.getElementById('site-icon')?.setAttribute('href', favicon)
    document.getElementById('apple-icon')?.setAttribute('href', '/apple-touch-icon.png' + query)
  }, [favicon])
  return null
}

function SiteLogo({ url, name, className }: { url: string; name: string; className: string }) {
  const [failed, setFailed] = useState(false)
  if (!url || failed) return <LogoMark className={className} />
  return <img src={url} alt={name} className={cn('shrink-0 object-contain', className)} onError={() => setFailed(true)} />
}

export function SiteBrand({ compact = false, labelClassName }: { compact?: boolean; labelClassName?: string }) {
  const { name, logoUrl = '' } = useSiteBrand()
  return (
    <>
      <SiteLogo key={logoUrl} url={logoUrl} name={name} className={compact ? 'size-5' : 'size-7'} />
      <span className={cn(compact ? 'min-w-0 break-words' : 'min-w-0 truncate font-serif text-xl font-[500] tracking-[-0.01em]', labelClassName)}>{name}</span>
    </>
  )
}
