import { usePortalAccount } from '@/features/auth/AccountProvider'
import { useLocalAction } from '@/lib/useLocalAction'
import { DateTime } from '@/components/DateTime'
import { FactorDialog, PreferencesCard } from '@/features/auth/AccountSettings'
import { clearPortalSession } from '@/app/portal-session'
import { useTranslation } from 'react-i18next'
import { useQueryClient } from '@tanstack/react-query'
import { Link, useNavigate } from '@tanstack/react-router'
import { useId, useState } from 'react'
import { api } from '@/api/client'
import { StatusDot } from '@/components/StatusDot'
import { Button, buttonVariants } from '@/components/ui/button'
import { DetailList } from '@/components/ui/detail-list'
import { Dialog } from '@/components/ui/dialog'
import { Card, Page, PageHeader, SectionHeader } from '@/components/ui/layout'
import { Notice } from '@/components/ui/notice'
import { AccountError, AccountField, EmailCodeButton, EmailCodeNotice, useEmailCode, validPassword, validUsername, type AccountSchema } from '@/features/auth/account-shared'

export function AccountPage() {
  const { t } = useTranslation()
  const account = usePortalAccount()
  const [dialog, setDialog] = useState<'username' | 'email' | 'password' | 'setup' | 'disable' | null>(null)
  if (!account) return null
  const { user } = account
  return <Page><PageHeader title={t('polish.accountSecurity')} description={t('polish.manageYourMerchantProfileSignInSecurity')} />
    <Card><SectionHeader title={t('audit.title')} description={t('audit.description')} actions={<Link to="/account/logs" className={buttonVariants()}>{t('audit.open')}</Link>} /></Card>
    <Card><SectionHeader title={t('polish.merchantProfile')} actions={<>{(['username', 'email', 'password'] as const).map((mode) => <Button key={mode} onClick={() => setDialog(mode)}>{mode === 'username' ? t('polish.changeUsername') : mode === 'email' ? t('polish.changeEmail') : t('polish.changePassword')}</Button>)}</>} /><DetailList columns={2} items={[{ label: t('polish.username'), value: user.username }, { label: t('polish.email'), value: user.email ?? '—' }, { label: 'PID', value: user.pid, mono: true }, { label: t('polish.createdAt'), value: <DateTime value={user.created_at} /> }]} /></Card>
    <Card><SectionHeader title={t('polish.twoFactorAuthentication')} description={user.totp_enabled ? t('polish.enabledAnAuthenticatorCodeIsRequiredTo') : t('polish.notEnabledProtectSignInAndSensitive')} actions={<StatusDot tone={user.totp_enabled ? 'ok' : 'off'}>{user.totp_enabled ? t('polish.enabled') : t('polish.notEnabled')}</StatusDot>} /><Button variant="primary" onClick={() => setDialog(user.totp_enabled ? 'disable' : 'setup')}>{user.totp_enabled ? t('polish.disableTwoFactorAuthentication') : t('polish.enableTwoFactorAuthentication')}</Button></Card>
    <PreferencesCard />
    {dialog && (dialog === 'setup' || dialog === 'disable' ? <FactorDialog mode={dialog} onClose={() => setDialog(null)} onChanged={account.refresh} /> : <IdentityDialog mode={dialog} user={user} onClose={() => setDialog(null)} onChanged={account.refresh} />)}
  </Page>
}

export function IdentityDialog({ mode, user, onClose, onChanged }: { mode: 'username' | 'email' | 'password'; user: AccountSchema['AuthUserDTO']; onClose: () => void; onChanged: () => Promise<void> }) {
  const { t } = useTranslation()
  const formId = useId()
  const action = useLocalAction(), mail = useEmailCode(), newMail = useEmailCode(), client = useQueryClient(), navigate = useNavigate()
  const [value, setValue] = useState(''), [confirmation, setConfirmation] = useState(''), [code, setCode] = useState(''), [newCode, setNewCode] = useState(''), [totp, setTOTP] = useState(''), [invalid, setInvalid] = useState('')
  const title = mode === 'username' ? t('polish.changeUsername') : mode === 'email' ? t('polish.changeEmail') : t('polish.changePassword')
  const busy = action.busy || mail.busy || newMail.busy
  const valid = mode === 'username' ? validUsername(value) : mode === 'email' ? /^[^\s@]+@[^\s@]+$/.test(value.trim()) && value.trim().toLowerCase() !== user.email?.toLowerCase() : validPassword(value, confirmation)
  async function sendOld() {
    if (!user.email || (mode === 'username' && !valid)) return
    await mail.send({ email: user.email, purpose: mode === 'username' ? 'change_username' : mode === 'email' ? 'change_email_old' : 'change_password', ...(mode === 'username' ? { target_username: value.trim() } : { target_email: user.email }) })
  }
  async function submit() {
    if (!valid || !code.trim() || (mode === 'email' && !newCode.trim()) || (user.totp_enabled && !/^\d{6}$/.test(totp))) { setInvalid(t('polish.checkYourDetailsEmailCodeAndThe')); return }
    setInvalid('')
    await action.run(async () => {
      const proof: AccountSchema['AuthSecurityProof'] = { email_code: code.trim(), ...(user.totp_enabled ? { totp_code: totp } : {}) }
      if (mode === 'password') {
        await api.changePassword({ password: value, password_confirmation: confirmation, security_proof: proof })
        api.forgetSession(); clearPortalSession(client, 'merchant')
        if (action.active.current) { setValue(''); setConfirmation(''); setCode(''); setTOTP('') }
        await navigate({ to: '/login', search: { notice: 'password_changed' }, replace: true })
      } else {
        if (mode === 'username') await api.changeUsername({ username: value.trim(), security_proof: proof })
        else await api.changeEmail({ email: value.trim(), old_email_code: code.trim(), new_email_code: newCode.trim(), ...(user.totp_enabled ? { totp_code: totp } : {}) })
        if (action.active.current) { setCode(''); setNewCode(''); setTOTP(''); await onChanged(); if (action.active.current) onClose() }
      }
    })
  }
  return <Dialog title={title} description={mode === 'password' ? t('polish.savingImmediatelyRevokesAllSessionsYouWill') : t('polish.verifyWithYourCurrentEmailAnAuthenticator')} busy={busy} onClose={onClose} footer={<Button type="submit" form={formId} variant="primary" loading={busy} disabled={!valid || !code.trim() || (mode === 'email' && !newCode.trim()) || (user.totp_enabled && !/^\d{6}$/.test(totp))}>{busy ? t('polish.saving') : t('polish.confirmSave')}</Button>}><form id={formId} className="flex flex-col gap-5" onSubmit={(event) => { event.preventDefault(); void submit() }}>
    <AccountField label={mode === 'username' ? t('polish.newUsername') : mode === 'email' ? t('polish.newEmail') : t('polish.newPassword')} type={mode === 'password' ? 'password' : mode === 'email' ? 'email' : 'text'} autoComplete={mode === 'password' ? 'new-password' : mode === 'email' ? 'email' : 'username'} required disabled={busy} value={value} onChange={(event) => { setValue(event.target.value); if (mode === 'username') setCode(''); if (mode === 'email') setNewCode('') }} />
    {mode === 'password' && <AccountField label={t('polish.confirmNewPassword')} type="password" autoComplete="new-password" required disabled={busy} value={confirmation} onChange={(event) => setConfirmation(event.target.value)} />}
    <p className="break-all text-caption text-text-2">{t('polish.currentEmail')}{user.email ?? t('polish.unavailablePleaseSignInAgain')}</p>
    <AccountField label={mode === 'email' ? t('polish.oldEmailVerificationCode') : t('polish.emailVerificationCode')} autoComplete="one-time-code" inputMode="numeric" required disabled={busy} value={code} onChange={(event) => setCode(event.target.value)} action={<EmailCodeButton mail={mail} label={mode === 'email' ? t('polish.getOldEmailCode') : undefined} disabled={busy || !user.email || (mode === 'username' && !valid)} onSend={() => { void sendOld() }} />} />
    {mode === 'email' && <AccountField label={t('polish.newEmailVerificationCode')} autoComplete="one-time-code" inputMode="numeric" required disabled={busy} value={newCode} onChange={(event) => setNewCode(event.target.value)} action={<EmailCodeButton mail={newMail} label={t('polish.getNewEmailCode')} disabled={busy || !valid} onSend={() => { void newMail.send({ email: value.trim(), target_email: value.trim(), purpose: 'change_email_new' }) }} />} />}
    {user.totp_enabled && <AccountField label={t('polish.authenticatorCode')} autoComplete="one-time-code" inputMode="numeric" maxLength={6} required disabled={busy} value={totp} onChange={(event) => setTOTP(event.target.value)} />}
    {invalid ? <Notice tone="error">{invalid}</Notice> : action.error != null ? <AccountError error={action.error} /> : <EmailCodeNotice mails={[mail, newMail]} />}
  </form></Dialog>
}
