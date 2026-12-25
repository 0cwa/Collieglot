use translator::language_detect::{detect_language, detect_language_robust_code};
use std::sync::{Arc, Mutex, atomic::{AtomicBool, Ordering}};
use translator::bergamot::{BergamotEngine, ModelPaths, TranslateCtx};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum VerifiedEngineError {
    #[error("model load rejected")]
    Load,
    #[error("engine unavailable")]
    Unavailable,
    #[error("translation failed")]
    Translate,
}

#[derive(uniffi::Object)]
pub struct VerifiedCancellation(AtomicBool);

#[uniffi::export]
impl VerifiedCancellation {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> { Arc::new(Self(AtomicBool::new(false))) }
    pub fn cancel(&self) { self.0.store(true, Ordering::Release); }
}

/// One engine per verified generation; no catalog, route or shared model cache.
#[derive(uniffi::Object)]
pub struct VerifiedNativeEngine { engine: Mutex<Option<BergamotEngine>> }

fn verified_paths(directory: &std::path::Path) -> Result<ModelPaths, VerifiedEngineError> {
    let meta = std::fs::symlink_metadata(directory).map_err(|_| VerifiedEngineError::Load)?;
    if !directory.is_absolute() || !meta.file_type().is_dir() { return Err(VerifiedEngineError::Load); }
    let role = |name: &str| -> Result<Option<std::path::PathBuf>, VerifiedEngineError> {
        let path = directory.join(name);
        match std::fs::symlink_metadata(&path) {
            Ok(meta) if path.parent() == Some(directory) && meta.file_type().is_file() => Ok(Some(path)),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            _ => Err(VerifiedEngineError::Load),
        }
    };
    let (vocabulary, target_vocabulary) = match (role("vocabulary")?, role("source-vocabulary")?, role("target-vocabulary")?) {
        (Some(shared), None, None) => (shared, None),
        (None, Some(source), Some(target)) => (source, Some(target)),
        _ => return Err(VerifiedEngineError::Load),
    };
    Ok(ModelPaths {
        model: role("model")?.ok_or(VerifiedEngineError::Load)?,
        vocabulary,
        shortlist: Some(role("shortlist")?.ok_or(VerifiedEngineError::Load)?),
        target_vocabulary,
    })
}

#[cfg(test)]
mod verified_paths_tests {
    use super::*;
    #[test]
    fn admits_only_fixed_regular_roles() {
        let dir = std::env::temp_dir().join(format!("verified-paths-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        for name in ["model", "vocabulary", "shortlist"] { std::fs::write(dir.join(name), b"fixture").unwrap(); }
        let paths = verified_paths(&dir).unwrap();
        assert_eq!(paths.model, dir.join("model"));
        assert_eq!(paths.vocabulary, dir.join("vocabulary"));
        assert_eq!(paths.shortlist, Some(dir.join("shortlist")));
        std::fs::remove_file(dir.join("model")).unwrap();
        std::fs::create_dir(dir.join("model")).unwrap();
        assert!(verified_paths(&dir).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn admits_split_vocabulary_and_rejects_mixed_roles() {
        let dir = std::env::temp_dir().join(format!("verified-split-paths-{}", std::process::id()));
        std::fs::create_dir(&dir).unwrap();
        for name in ["model", "source-vocabulary", "target-vocabulary", "shortlist"] { std::fs::write(dir.join(name), b"fixture").unwrap(); }
        let paths = verified_paths(&dir).unwrap();
        assert_eq!(paths.vocabulary, dir.join("source-vocabulary"));
        assert_eq!(paths.target_vocabulary, Some(dir.join("target-vocabulary")));
        std::fs::write(dir.join("vocabulary"), b"fixture").unwrap();
        assert!(verified_paths(&dir).is_err());
        std::fs::remove_dir_all(dir).unwrap();
    }
}

#[uniffi::export]
impl VerifiedNativeEngine {
    #[uniffi::constructor]
    pub fn load(generation_directory: String) -> Result<Arc<Self>, VerifiedEngineError> {
        let directory = std::path::PathBuf::from(generation_directory);
        let paths = verified_paths(&directory)?;
        let mut engine = BergamotEngine::new();
        engine.load_model_into_cache(&paths, "verified").map_err(|_| VerifiedEngineError::Load)?;
        Ok(Arc::new(Self { engine: Mutex::new(Some(engine)) }))
    }

    pub fn translate(&self, text: String, cancellation: Arc<VerifiedCancellation>) -> Result<Option<String>, VerifiedEngineError> {
        let guard = self.engine.lock().map_err(|_| VerifiedEngineError::Unavailable)?;
        let engine = guard.as_ref().ok_or(VerifiedEngineError::Unavailable)?;
        if cancellation.0.load(Ordering::Acquire) { return Ok(None); }
        let ctx = TranslateCtx { cancel: &cancellation.0, on_progress: &|_, _| {} };
        let result = engine.translate_multiple_ctx(&[text], "verified", &ctx).map_err(|_| VerifiedEngineError::Translate)?;
        match result { None => Ok(None), Some(mut values) if values.len() == 1 => Ok(values.pop()), _ => Err(VerifiedEngineError::Translate) }
    }

    /// Blocks behind an in-flight call and drops the native model before returning.
    pub fn shutdown(&self) -> Result<(), VerifiedEngineError> {
        let mut guard = self.engine.lock().map_err(|_| VerifiedEngineError::Unavailable)?;
        drop(guard.take());
        Ok(())
    }
}

#[uniffi::export]
pub fn detect_language_record(
    text: String,
    hint: Option<String>,
) -> Option<translator::DetectionResult> {
    let hint = hint.map(translator::LanguageCode::from);
    detect_language(&text, hint.as_ref())
}

/// A detection candidate and the writing system the catalog records for it.
/// The script travels with the code because this entry point is free-standing
/// and has no catalog to resolve one against.
#[derive(uniffi::Record)]
pub struct AvailableLanguage {
    pub code: String,
    pub script: translator::script::Script,
}

#[uniffi::export]
pub fn detect_language_robust_code_record(
    text: String,
    hint: Option<String>,
    available_languages: Vec<AvailableLanguage>,
) -> Option<String> {
    let hint = hint.map(translator::LanguageCode::from);
    let available = available_languages
        .into_iter()
        .map(|language| translator::api::ScriptedLanguage {
            code: translator::LanguageCode::from(language.code),
            script: language.script,
        })
        .collect::<Vec<_>>();
    detect_language_robust_code(&text, hint.as_ref(), &available).map(|code| code.code)
}

#[uniffi::export]
pub fn html_translatable_text(html: String) -> String {
    translator::html_translate::translatable_text(std::slice::from_ref(&html))
}

#[uniffi::export]
pub fn script_may_write(script: translator::script::Script, text: String) -> bool {
    script.may_write(&text)
}
