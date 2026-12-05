import { useEffect } from 'react'
import type { User } from '../../types'
import { href, navigate, type Route } from '../../router'
import { useDocumentTitle } from '../../hooks'
import { PageHeader, Tabs } from '../../ui'
import SourcesPage from './Sources'
import TargetsPage from './Targets'
import RulesPage from './Rules'

export const CONFIG_TABS = [
  { key: 'sources', label: 'Sources' },
  { key: 'targets', label: 'Targets' },
  { key: 'rules', label: 'Rules' },
] as const

export default function Config({ route, user }: { route: Route; user: User }) {
  const tab = route.segments[1] ?? 'sources'
  const known = CONFIG_TABS.some((item) => item.key === tab)
  useDocumentTitle('Configuration')

  useEffect(() => {
    if (!known) navigate(href('/config/sources'), { replace: true })
  }, [known])

  return (
    <div className="stack">
      <PageHeader
        title="Configuration"
        lead="What can send events in, where matching events go, and the rules that decide it."
      />

      <Tabs
        current={href(`/config/${known ? tab : 'sources'}`)}
        items={CONFIG_TABS.map((item) => ({ href: href(`/config/${item.key}`), label: item.label }))}
      />

      {!known ? null : tab === 'sources' ? (
        <SourcesPage user={user} />
      ) : tab === 'targets' ? (
        <TargetsPage user={user} />
      ) : (
        <RulesPage user={user} />
      )}
    </div>
  )
}
