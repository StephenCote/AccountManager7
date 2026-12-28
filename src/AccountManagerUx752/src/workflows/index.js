/**
 * Workflow index — exports all workflow command handlers.
 * These are registered on objectPage in object.js so form command
 * buttons dispatch to the correct workflow.
 */

export { contentIndex, contentIndexList, openContentIndexDialog, summarize, vectorize, pageIndex } from './contentIndex.js';
export { vectorizeObject, rebuildEmbeddings } from './vectorize.js';
export { buildPageIndex, deletePageIndex } from './pageIndex.js';
export { exportGroup, buildGroupExport, checkGroupExport, downloadGroupExport } from './groupExport.js';
export { reimage } from './reimage.js';
export { reimageApparel } from './reimageApparel.js';
export { memberCloud } from './memberCloud.js';
export { adoptCharacter } from './adoptCharacter.js';
export { outfitBuilder } from './outfitBuilder.js';
export { pictureBook } from './pictureBook.js';
export { makeFact } from './makeFact.js';
export { startGameWithCharacter } from './startGameWithCharacter.js';
