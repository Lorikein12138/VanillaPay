import { createLazyFileRoute } from '@tanstack/react-router'
import { ConsoleSettingsPage } from '@/features/console/SettingsPage'

export const Route = createLazyFileRoute('/console/seo')({
  component: () => <ConsoleSettingsPage group="seo" />,
})
