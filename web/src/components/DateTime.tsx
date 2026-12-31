import { useTranslation } from 'react-i18next'

export function DateTime({ value }: { value: string | null }) {
  const { i18n } = useTranslation()
  if (!value || Number.isNaN(Date.parse(value))) return <>—</>
  return <time dateTime={value}>{formatDateTime(value, i18n.resolvedLanguage)}</time>
}

export function formatDateTime(value: string | null, language: string | undefined) {
  if (!value || Number.isNaN(Date.parse(value))) return '—'
  return new Intl.DateTimeFormat(language, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
}
