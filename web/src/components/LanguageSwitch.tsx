import { useTranslation } from 'react-i18next'
import { changeLanguage, hasServerSEO, languages, publicPageLanguage, publicLanguageHref, publicLanguageSearch, storeLanguage } from '@/lib/i18n'
import { useLocation, useNavigate } from '@tanstack/react-router'
import { useMerchantAccount } from '@/features/merchant/AccountProvider'
import { DropdownMenu } from './ui/dropdown-menu'

export function LanguageSwitch() {
  const { t, i18n } = useTranslation()
  const account = useMerchantAccount()
  const location = useLocation()
  const navigate = useNavigate()
  const value = i18n.resolvedLanguage === 'en' ? 'en' : 'zh-CN'
  return <DropdownMenu label={t('language.label')} currentLabel={t(`language.${value}`)}
    trigger={<span aria-hidden="true">{value === 'en' ? 'EN' : '中'}</span>}
    disabled={account?.busy} value={value}
    options={languages.map((language) => ({ value: language, label: t(`language.${language}`), lang: language }))}
    onValueChange={(locale) => {
      if (account) void account.save({ ...account.preferences, locale })
      else if (publicPageLanguage(location.pathname, location.searchStr)) {
        storeLanguage(locale)
        if (hasServerSEO()) window.location.assign(publicLanguageHref(location.pathname, locale))
        else if (location.pathname.startsWith('/legal/'))
          void navigate({ to: '/legal/$kind', params: { kind: location.pathname.endsWith('/terms') ? 'terms' : 'privacy' }, search: publicLanguageSearch(locale) })
        else void navigate({ to: '/', search: publicLanguageSearch(locale) })
      }
      else void changeLanguage(i18n, locale)
    }} />
}
