export const DEFAULT_GALLERY_AMAP_WEB_KEY: string = "";
export const DEFAULT_GALLERY_API_BASE_URL: string = "";
export const DEFAULT_GALLERY_API_KEY: string = "";
export const DEFAULT_GALLERY_EMBEDDING_API_KEY: string = "";
export const DEFAULT_GALLERY_EMBEDDING_BASE_URL: string = "";
export const DEFAULT_GALLERY_EMBEDDING_CONCURRENCY: string = "1";
export const DEFAULT_GALLERY_EMBEDDING_MODE: string = "";
export const DEFAULT_GALLERY_EMBEDDING_MODEL: string = "";
export const DEFAULT_GALLERY_IMAGE_SCALE: string = "1";
export const DEFAULT_GALLERY_MODEL: string = "";
export const DEFAULT_GALLERY_MODEL_CONCURRENCY: string = "1";
export const DEFAULT_GALLERY_OCR_CONCURRENCY: string = "1";
export const DEFAULT_GALLERY_PARALLEL_FIELD_REQUESTS: string = "false";
export const DEFAULT_GALLERY_SKIP_OCR: string = "false";
export const DEFAULT_GALLERY_USE_OCR_KEYWORD_FILTER: string = "false";
export const GALLERY_AMAP_WEB_KEY_DEFAULT_SNAPSHOT: string = "gallery_amap_web_key_default_snapshot";
export const GALLERY_API_BASE_URL_DEFAULT_SNAPSHOT: string = "gallery_api_base_url_default_snapshot";
export const GALLERY_API_KEY_DEFAULT_SNAPSHOT: string = "gallery_api_key_default_snapshot";
export const GALLERY_EMBEDDING_API_KEY_DEFAULT_SNAPSHOT: string = "gallery_embedding_api_key_default_snapshot";
export const GALLERY_MODEL_DEFAULT_SNAPSHOT: string = "gallery_model_default_snapshot";
export function registerGallerySettingsDefaults(): void {}
export function galleryApiUsesLegacyDefaults(url: string, model: string): boolean { return url.length === 0 && model.length === 0; }
