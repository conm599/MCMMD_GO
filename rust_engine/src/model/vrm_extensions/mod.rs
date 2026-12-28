//! 负责解析 VRM 扩展并生成运行时元数据。
//!
//! The runtime metadata shape is intentionally modeled after UniVRM's runtime
//! semantics:
//! - `Packages/VRM10/Runtime/Components/Vrm10Runtime/*.cs`
//! - `Packages/VRM10/Runtime/Components/FirstPerson/*.cs`
//! - `Packages/VRM10/Runtime/Components/LookAt/*.cs`
//! - `Packages/VRM10/Runtime/Components/Constraint/*.cs`
//! - `Packages/VRM10/Runtime/Components/Expression/*.cs`
//!   The original UniVRM implementation is MIT licensed.

mod json_helpers;
mod spring_bone;
#[cfg(test)]
mod tests;
mod types;
mod vrm0;
mod vrm1;

pub use types::*;

use crate::MmdError;
use vrm0::parse_vrm_0x;
use vrm1::parse_vrm_1_0;

pub fn parse_vrm_extensions(document: &gltf::Document) -> crate::Result<VrmExtensions> {
    let json_root = document.as_json();
    let extensions = json_root
        .extensions
        .as_ref()
        .ok_or_else(|| MmdError::VrmParse("missing glTF extensions".into()))?;

    if extensions.others.contains_key("VRMC_vrm") {
        parse_vrm_1_0(&extensions.others, json_root)
    } else if extensions.others.contains_key("VRM") {
        parse_vrm_0x(&extensions.others, json_root)
    } else {
        Err(MmdError::VrmParse(
            "missing VRM or VRMC_vrm extension".into(),
        ))
    }
}

