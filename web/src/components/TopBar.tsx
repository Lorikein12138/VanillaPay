import { Link } from '@tanstack/react-router'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { LanguageSwitch } from '@/components/LanguageSwitch'
import { SiteBrand, useSiteBrand } from '@/components/SiteBrand'
import { ThemeSwitch } from '@/components/ThemeSwitch'
import { cn } from '@/lib/utils'
import { hasServerSEO, publicLanguageSearch } from '@/lib/i18n'

/** Shared page header with optional navigation and trailing actions. */
export function TopBar({ children, actions, compact = false }: { children?: ReactNode; actions?: ReactNode; compact?: boolean }) {
  const { t, i18n } = useTranslation()
  const { name } = useSiteBrand()

  return (
    <header className="border-b-[0.5px] border-border">
      <div className={cn("mx-auto flex max-w-[1200px] items-center justify-between gap-2 px-3 sm:gap-3 sm:px-6", compact ? "min-h-12" : "min-h-[68px]")}>
        <Link to="/" search={publicLanguageSearch(i18n.language)} reloadDocument={hasServerSEO()} aria-label={t('common.home', { name })} className="flex min-h-11 min-w-0 items-center gap-2.5 rounded-control text-text">
          <SiteBrand labelClassName="text-lg sm:text-xl" />
        </Link>
        <div className="flex shrink-0 items-center gap-1">
          {children}
          <LanguageSwitch />
          <ThemeSwitch />
          {actions && (
            <div className="flex items-center gap-1 empty:hidden before:mx-1.5 before:h-5 before:w-px before:bg-border-strong before:content-['']">
              {actions}
            </div>
          )}
        </div>
      </div>
    </header>
  )
}
