import { APIError } from '@/api/client'
import type { components } from '@/api/schema'

export function moduleError(error: unknown): string {
  if (!(error instanceof APIError)) return error instanceof Error ? error.message : 'polish.theOperationFailedPleaseTryAgain'
  const messages: Partial<Record<components['schemas']['ErrorCode'], string>> = {
    CSRF_FAILED: 'polish.yourSecurityTokenExpiredRefreshThePage', INVALID_CODE: 'polish.theEmailCodeIsInvalidOrExpired', INVALID_2FA: 'polish.theAuthenticatorCodeIsInvalidOrAlready',
    INVALID_QR: 'polish.theChannelSCodeCouldNotBe', UPLOAD_TOO_LARGE: 'polish.theImageMustNotExceed5Mib', UNSUPPORTED_MEDIA_TYPE: 'polish.onlyPngAndJpegImagesAreSupported',
    TTL_OUT_OF_RANGE: 'polish.theOrderLifetimeExceedsPlatformLimitsReload', FLOAT_OUT_OF_RANGE: 'polish.theAdjustmentAmountExceedsPlatformLimitsReload', CHANNEL_NOT_ALLOWED: 'polish.thisChannelIsUnavailable', CHANNEL_LOCKED: 'polish.thisChannelIsLockedTryAgainLater',
    VALIDATION_ERROR: 'polish.checkTheInputFormatAndRangeThen',
    DAILY_LIMIT_EXCEEDED: 'risk.errors.dailyLimit', IP_DAILY_LIMIT_EXCEEDED: 'risk.errors.ipDailyLimit',
    IP_BLOCKED: 'checkout.ipBlocked', NAME_BLOCKED: 'risk.errors.nameBlocked', URL_DOMAIN_NOT_ALLOWED: 'risk.errors.domainBlocked',
    CHECKOUT_VERIFICATION_REQUIRED: 'checkout.verificationHelp',
    QR_UNAVAILABLE: 'polish.uploadACollectionCodeForThisChannel', DEVICE_ALREADY_BOUND: 'polish.aDeviceIsAlreadyBoundRefreshThe',
    INVALID_PUBLIC_KEY: 'polish.invalidPublicKeyUseASupportedRsa', MAIL_UNAVAILABLE: 'polish.verificationEmailIsTemporarilyUnavailableTryAgain',
  }
  if (error.problem && messages[error.problem.code]) return messages[error.problem.code]!
  if (error.status === 0) return 'polish.theNetworkConnectionFailedPleaseTryAgain'
  if (error.status === 409) return 'polish.theStateOrVersionChangedAndHas'
  if (error.status === 429) return 'polish.tooManyRequestsWaitForTheCountdown'
  if (error.status === 404) return 'polish.theRecordDoesNotExistOrHas'
  if (error.status === 401) return 'polish.yourSessionExpiredPleaseSignInAgain'
  if (error.status === 403) return 'polish.youDoNotHavePermissionToPerform'
  return 'polish.theServiceIsTemporarilyUnavailableTryAgain'
}
