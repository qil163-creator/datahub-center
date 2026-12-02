import { requestClient } from '#/api/request';

export interface MarketApiDocumentImpact {
  documents: {
    assetId: number | string;
    assetName: string;
    assetVersion?: string;
  }[];
  truncated: boolean;
}

export function getMarketApiDocumentImpact(apiId: number | string) {
  return requestClient.get<MarketApiDocumentImpact>(
    '/asset/market/resource/api-document-impacts',
    { params: { apiId } },
  );
}
