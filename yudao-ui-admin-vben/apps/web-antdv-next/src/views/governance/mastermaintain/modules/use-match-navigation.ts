import type { GovernanceMasterDataApi } from '#/api/governance/masterdata';

import { computed } from 'vue';
import { useRouter } from 'vue-router';

import { useAccess } from '@vben/access';

const routeName = 'GovernanceMasterMatch';

export function useMatchNavigation() {
  const router = useRouter();
  const { hasAccessByCodes } = useAccess();
  const canOpenMatch = computed(
    () => hasAccessByCodes(['governance:master-match:query']) && router.hasRoute(routeName),
  );

  function openMatch(model?: GovernanceMasterDataApi.Model) {
    if (!canOpenMatch.value || model?.id == null) return;
    void router.push({ name: routeName, query: { modelId: String(model.id) } });
  }

  return { canOpenMatch, openMatch };
}
