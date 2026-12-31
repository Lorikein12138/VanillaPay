import { usePortalAccount } from '@/features/auth/AccountProvider'
import { useLocalAction } from '@/lib/useLocalAction'
import { Select, SelectOption } from '@/components/ui/select'
import { useTranslation } from 'react-i18next'
import QRCode from 'qrcode'
import { useEffect, useId, useState } from 'react'
import { api, APIError } from '@/api/client'
import { Button } from '@/components/ui/button'
import { CopyField } from '@/components/ui/copy-button'
import { formatCountdown } from '@/components/ui/countdown'
import { Dialog } from '@/components/ui/dialog'
import { Field, FieldGrid } from '@/components/ui/field'
import { Card, SectionHeader } from '@/components/ui/layout'
import { Notice } from '@/components/ui/notice'
import { AccountError, AccountField, useSecondsUntil, type AccountSchema } from '@/features/auth/account-shared'

export function FactorDialog({ mode, onClose, onChanged, client = api }: { client?: Pick<typeof api, 'setupTOTP' | 'confirmTOTP' | 'disableTOTP'>; mode: 'setup' | 'disable'; onClose: () => void; onChanged: () => Promise<void> }) {
  const { t } = useTranslation()
  const action = useLocalAction(), formId = useId()
  const [password, setPassword] = useState(''), [code, setCode] = useState('')
  const [setup, setSetup] = useState<AccountSchema['AuthTOTPSetup'] | null>(null), [recovery, setRecovery] = useState<string[] | null>(null), [expired, setExpired] = useState(false)
  const remaining = useSecondsUntil(setup ? Date.parse(setup.expires_at) : 0)
  useEffect(() => {
    if (!setup) return
    const timer = setTimeout(() => { setSetup(null); setCode(''); setExpired(true) }, Math.max(0, Date.parse(setup.expires_at) - Date.now()))
    return () => clearTimeout(timer)
  }, [setup])
  function close() { setSetup(null); setRecovery(null); setPassword(''); setCode(''); onClose() }
  async function submit() {
    if ((mode === 'disable' || !setup) && !password) return
    if ((mode === 'disable' || setup) && !/^\d{6}$/.test(code)) return
    await action.run(async () => {
      if (mode === 'disable') {
        await client.disableTOTP({ password, totp_code: code })
        if (action.active.current) { setPassword(''); setCode(''); await onChanged(); if (action.active.current) close() }
      } else if (!setup) {
        const result = await client.setupTOTP({ password })
        if (action.active.current) { setPassword(''); const valid = Date.parse(result.expires_at) > Date.now(); setSetup(valid ? result : null); setExpired(!valid) }
      } else {
        try {
          const result = await client.confirmTOTP({ setup_id: setup.setup_id, totp_code: code })
          if (action.active.current) { setSetup(null); setCode(''); setRecovery(result.recovery_codes ?? []); await onChanged() }
        } catch (error) {
          if (action.active.current && error instanceof APIError && error.problem?.code === 'CHALLENGE_EXPIRED') { setSetup(null); setCode(''); setExpired(true) }
          throw error
        }
      }
    })
  }
  function download() {
    if (!recovery) return
    const url = URL.createObjectURL(new Blob([recovery.join('\n') + '\n'], { type: 'text/plain;charset=utf-8' }))
    const link = document.createElement('a'); link.href = url; link.download = 'vanillapay-recovery-codes.txt'; link.click()
    setTimeout(() => URL.revokeObjectURL(url), 0)
  }
  return <Dialog title={recovery ? t('polish.saveRecoveryCodes') : mode === 'setup' ? t('polish.enableTwoFactorAuthentication') : t('polish.disableTwoFactorAuthentication')} description={recovery ? t('polish.theseRecoveryCodesAreShownOnceAnd') : mode === 'setup' ? t('polish.verifyYourCurrentPasswordScanTheQr') : t('polish.enterYourCurrentPasswordAndAFresh')} busy={action.busy} onClose={close} footer={recovery ? <Button onClick={download}>{t('polish.downloadRecoveryCodesTxt')}</Button> : <Button form={formId} type="submit" variant="primary" loading={action.busy} disabled={(!setup && !password) || ((setup || mode === 'disable') && !/^\d{6}$/.test(code))}>{action.busy ? t('polish.processing') : mode === 'disable' ? t('polish.confirmDisableTwoFactorAuthentication') : setup ? t('polish.confirmEnable') : t('polish.verifyPasswordAndGenerate')}</Button>}>
    {recovery ? <CopyField value={recovery.join('\n')} label={t('polish.copyRecoveryCodes')}><div data-testid="recovery-codes" className="grid grid-cols-2 gap-x-4 gap-y-2">{recovery.map((value) => <span key={value}>{value}{'\n'}</span>)}</div></CopyField> : <form id={formId} className="flex flex-col gap-5" onSubmit={(event) => { event.preventDefault(); void submit() }}>
      {expired && <Notice tone="info">{t('polish.setupExpiredEnterYourPasswordAgainTo')}</Notice>}
      {setup ? <><TOTPSecret setup={setup} /><p className="text-center text-caption text-text-3">{t('polish.setupRemaining', { time: formatCountdown(remaining) })}</p></> : <AccountField label={t('polish.currentPassword')} type="password" autoComplete="current-password" required value={password} disabled={action.busy} onChange={(event) => setPassword(event.target.value)} />}
      {(setup || mode === 'disable') && <AccountField label={t('polish.authenticatorCode')} autoComplete="one-time-code" inputMode="numeric" maxLength={6} required value={code} disabled={action.busy} onChange={(event) => setCode(event.target.value)} />}
      {action.error != null && <AccountError error={action.error} />}
    </form>}
  </Dialog>
}

function TOTPSecret({ setup }: { setup: AccountSchema['AuthTOTPSetup'] }) {
  const { t } = useTranslation()
  const [qr, setQR] = useState(''), [failed, setFailed] = useState(false)
  useEffect(() => {
    let active = true
    void QRCode.toDataURL(setup.otpauth_url, { width: 240, margin: 3 }).then((result) => { if (active) setQR(result) }, () => { if (active) setFailed(true) })
    return () => { active = false }
  }, [setup])
  return <div className="space-y-4 text-center">{qr && <img data-testid="totp-qr" className="mx-auto w-60 max-w-full rounded-control" src={qr} alt={t('polish.authenticatorSetupQrCode')} />}{failed && <Notice tone="error">{t('polish.couldNotGenerateTheQrCodeEnter')}</Notice>}<p className="text-caption text-text-2">{t('polish.manualSetupSecret')}</p><CopyField testId="totp-secret" value={setup.secret} label={t('polish.copyAuthenticatorSecret')} /></div>
}

export function PreferencesCard() {
  const { t } = useTranslation(), account = usePortalAccount(), id = useId()
  if (!account) return null
  return <Card><SectionHeader title={t('polish.preferences')} description={t('polish.yourSavedPreferencesApplyAfterSignIn')} /><FieldGrid><Field label={t('polish.language')} htmlFor={id+'-language'}><Select id={id+'-language'} aria-label={t('polish.accountLanguage')} disabled={account.busy} value={account.preferences.locale} onValueChange={(next) => { void account.save({ ...account.preferences, locale: next === 'en' ? 'en' : 'zh-CN' }) }}><SelectOption value="zh-CN">{t('polish.chinese')}</SelectOption><SelectOption value="en">English</SelectOption></Select></Field><Field label={t('polish.theme')} htmlFor={id+'-theme'}><Select id={id+'-theme'} aria-label={t('polish.accountTheme')} disabled={account.busy} value={account.preferences.theme} onValueChange={(next) => { const theme = next; if (theme === 'system' || theme === 'light' || theme === 'dark') void account.save({ ...account.preferences, theme }) }}><SelectOption value="system">{t('polish.system')}</SelectOption><SelectOption value="light">{t('polish.light')}</SelectOption><SelectOption value="dark">{t('polish.dark')}</SelectOption></Select></Field></FieldGrid></Card>
}
