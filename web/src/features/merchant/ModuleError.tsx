import { useTranslation } from 'react-i18next'
import { Button } from '@/components/ui/button'
import { Notice } from '@/components/ui/notice'
import { moduleError } from './module-error'

export function ModuleError({ error, retry }: { error: unknown; retry?: () => void }) {
  const { t } = useTranslation()
  const message = moduleError(error)
  return <Notice tone="error" action={retry && <Button onClick={retry}>{t('error.retry')}</Button>}>{t(message, { defaultValue: message })}</Notice>
}
