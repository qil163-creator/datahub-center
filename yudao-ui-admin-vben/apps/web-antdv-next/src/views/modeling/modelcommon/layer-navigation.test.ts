import { describe, expect, it } from 'vitest';

import {
  groupLayersByCategory,
  prepareLayerNavigation,
} from './layer-navigation';

const categories = [
  { label: '贴源层', value: 'SOURCE' },
  { label: '公共层', value: 'COMMON' },
  { label: '应用层', value: 'APPLICATION' },
];

describe('modeling layer navigation', () => {
  it('groups layers under dictionary categories in dictionary order and keeps large IDs lossless', () => {
    const result = groupLayersByCategory(
      [
        {
          id: '9223372036854775807',
          category: 'APPLICATION',
          layerCode: 'ADS',
        },
        { id: 2, category: 'COMMON', layerCode: 'DWD' },
        { id: 3, category: 'SOURCE', layerCode: 'ODS' },
      ],
      categories,
    );
    expect(result.map((item) => item.id)).toEqual([
      'category:SOURCE',
      'category:COMMON',
      'category:APPLICATION',
      '9223372036854775807',
      '2',
      '3',
    ]);
    expect(result.map((item) => item.selectable)).toEqual([
      false,
      false,
      false,
      true,
      true,
      true,
    ]);
    expect(result[1]?.layerName).toBe('公共层');
    expect(result[3]?.parentId).toBe('category:APPLICATION');
  });

  it('falls back to the raw value for categories missing from the dictionary and roots uncategorized layers', () => {
    const result = groupLayersByCategory(
      [
        { id: 1, category: 'CATEGORY_900', layerCode: 'SBX' },
        { id: 2, category: 'COMMON', layerCode: 'DWD' },
        { id: 3, layerCode: 'TMP' },
      ],
      categories,
    );
    expect(
      result.filter((item) => !item.selectable).map((item) => item.layerName),
    ).toEqual(['公共层', 'CATEGORY_900']);
    expect(result.find((item) => item.id === '3')?.parentId).toBe('0');
  });

  it('keeps the category of matching layers when searching and does not mutate API records', () => {
    const items = [
      { id: 2, category: 'COMMON', layerCode: 'DWD', layerName: '明细层' },
      { id: 3, category: 'APPLICATION', layerCode: 'ADS', layerName: '应用层' },
    ];
    const result = prepareLayerNavigation(items, categories, ' dWd ');
    expect(result.map((item) => item.id)).toEqual(['category:COMMON', '2']);
    expect(items[0]).toEqual({
      id: 2,
      category: 'COMMON',
      layerCode: 'DWD',
      layerName: '明细层',
    });
    expect(prepareLayerNavigation(items, categories, '公共层')).toEqual([]);
  });

  it('hides the 贴源层 category and its layers from model navigation', () => {
    const result = prepareLayerNavigation(
      [
        { id: 11, category: 'SOURCE', layerCode: 'ODS' },
        { id: 21, category: 'COMMON', layerCode: 'DWD' },
      ],
      categories,
    );
    expect(result.map((item) => item.id)).toEqual(['category:COMMON', '21']);
  });
});
