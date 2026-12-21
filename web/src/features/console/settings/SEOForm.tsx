import { useCallback } from 'react'
import { useTranslation } from 'react-i18next'
import { Field } from '@/components/ui/field'
import { Textarea } from '@/components/ui/input'
import { AccountField } from '@/features/auth/account-shared'
import type { Settings, SettingsDrafts } from '../settings-data'
import { SiteImageField } from './SiteForm'
import { usePublicConfig } from '@/lib/public-config'

const locales = ['zh_CN', 'en'] as const
type SEO = SettingsDrafts['seo']

export function SEOForm({ value, settings, update, setUploading, errorText }: {
  value: SEO
  settings: Settings
  update: (patch: Partial<SEO>) => void
  setUploading: (busy: boolean) => void
  errorText: (key: string) => string | undefined
}) {
  const { t } = useTranslation()
  const { data } = usePublicConfig()
  const markUpload = useCallback((_kind: string, busy: boolean) => setUploading(busy), [setUploading])
  const cover = value.cover_asset_id || settings.site.logo_asset_id
  const origin = value.canonical_origin.trim().replace(/\/$/, '') ||
    (!settings.seo.canonical_origin ? data?.seo?.canonical_origin : undefined) || t('consoleSettings.seoOriginFallback')
  return <div className="space-y-6">
    <div className="grid gap-5 md:grid-cols-2">
      {locales.map((locale) => {
        const id = `seo-description-${locale}`
        const error = errorText(`description_${locale}`)
        return <div key={locale} className="min-w-0 space-y-4">
          <AccountField label={t(`consoleSettings.seoTitle_${locale}`)} hint={t('consoleSettings.seoTitleHint')}
            value={value.title[locale]} error={errorText(`title_${locale}`)}
            onChange={(event) => update({ title: { ...value.title, [locale]: event.target.value } })} />
          <Field label={t(`consoleSettings.seoDescription_${locale}`)} htmlFor={id} hint={t('consoleSettings.seoDescriptionHint')} error={error}>
            <Textarea id={id} value={value.description[locale]} aria-invalid={!!error || undefined}
              aria-describedby={id + '-hint'} rows={4}
              onChange={(event) => update({ description: { ...value.description, [locale]: event.target.value } })} />
          </Field>
        </div>
      })}
    </div>
    <AccountField label={t('consoleSettings.seoOrigin')} hint={t('consoleSettings.seoOriginHint')}
      value={value.canonical_origin} placeholder="https://pay.example.com" error={errorText('canonical_origin')}
      onChange={(event) => update({ canonical_origin: event.target.value })} />
    <SiteImageField kind="seo-cover" asset={value.cover_asset_id} saved={settings.seo.cover_asset_id}
      update={(id) => update({ cover_asset_id: id })} markUpload={markUpload} />
    <div className="space-y-3 border-t border-border pt-5">
      <h3 className="m-0 font-semibold text-text">{t('consoleSettings.seoPreview')}</h3>
      <div className="grid min-w-0 gap-3 md:grid-cols-2">
        {locales.map((locale) => (
          <div key={locale} className="min-w-0 overflow-hidden rounded-control border border-border p-4 [overflow-wrap:anywhere]">
            <div className="flex gap-3">
              <img src={cover ? `/media/${encodeURIComponent(cover)}` : '/apple-touch-icon.png'} alt="" className="size-16 shrink-0 rounded-control object-contain" />
              <div className="min-w-0 space-y-1">
                <p className="m-0 text-caption text-text-3">{t(`consoleSettings.seoTitle_${locale}`)}</p>
                <p className="m-0 text-body font-semibold">{value.title[locale].trim() || settings.site.site_name}</p>
                <p className="m-0 text-caption text-text-3">{origin}/{locale === 'en' && settings.home.mode !== 'html' ? '?lang=en' : ''}</p>
              </div>
            </div>
            <p className="mb-0 mt-2 whitespace-pre-wrap text-label text-text-2">
              {value.description[locale].trim() || (settings.home.mode === 'default' ? t(`consoleSettings.seoDefaultDescription_${locale}`, { name: settings.site.site_name }) : '')}
            </p>
          </div>
        ))}
      </div>
    </div>
  </div>
}
