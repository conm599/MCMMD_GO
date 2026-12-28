//! MMD 材质定义

use glam::{Vec3, Vec4};

/// MMD 材质
#[derive(Clone, Debug)]
pub struct MmdMaterial {
    pub name: String,
    pub diffuse: Vec4,
    pub specular: Vec3,
    pub specular_strength: f32,
    pub ambient: Vec3,
    pub edge_color: Vec4,
    pub edge_scale: f32,
    pub texture_index: i32,
    pub environment_index: i32,
    pub toon_index: i32,
    pub draw_flags: u8,
}

impl MmdMaterial {
    /// 是否双面渲染
    pub fn is_double_sided(&self) -> bool {
        (self.draw_flags & 0x01) != 0
    }

    /// 是否投射地面阴影 (GroundShadow, bit 1)
    pub fn ground_shadow(&self) -> bool {
        (self.draw_flags & 0x02) != 0
    }

    /// 是否投射到阴影贴图 (DrawShadow, bit 2)
    pub fn draws_shadow(&self) -> bool {
        (self.draw_flags & 0x04) != 0
    }

    /// 是否接收阴影 (ReceiveShadow, bit 3)
    pub fn receives_shadow(&self) -> bool {
        (self.draw_flags & 0x08) != 0
    }

    /// 是否绘制边缘
    pub fn has_edge(&self) -> bool {
        (self.draw_flags & 0x10) != 0
    }
}

impl Default for MmdMaterial {
    fn default() -> Self {
        Self {
            name: String::new(),
            diffuse: Vec4::new(1.0, 1.0, 1.0, 1.0),
            specular: Vec3::new(0.0, 0.0, 0.0),
            specular_strength: 0.0,
            ambient: Vec3::new(0.5, 0.5, 0.5),
            edge_color: Vec4::new(0.0, 0.0, 0.0, 1.0),
            edge_scale: 1.0,
            texture_index: -1,
            environment_index: -1,
            toon_index: -1,
            draw_flags: 0,
        }
    }
}

/// 将线性 RGBA（[0, 1]）打包为与 DrawCommand 一致的 RGBA8（小端序）。
pub(crate) fn pack_material_rgba8(red: f32, green: f32, blue: f32, alpha: f32) -> u32 {
    let channel = |value: f32| (value.clamp(0.0, 1.0) * 255.0).round() as u32;
    channel(red) | (channel(green) << 8) | (channel(blue) << 16) | (channel(alpha) << 24)
}

/// 轻量脸部材质识别（仅建缓存/拓扑时运行一次），用于二次元 3渲2 柔和阴影与细描边。
pub(crate) fn is_face_material_name(name: &str) -> bool {
    const EXCLUDE_CJK: [&str; 12] = ["髮", "髪", "发", "眼", "目", "眉", "睫", "まつげ", "瞳", "口", "齿", "歯"];
    const EXCLUDE_ASCII: [&[u8]; 10] = [
        b"hair", b"eye", b"brow", b"lash", b"pupil", b"iris", b"mouth", b"tooth", b"teeth", b"lip",
    ];
    if EXCLUDE_CJK.iter().any(|t| name.contains(t)) {
        return false;
    }
    let bytes = name.as_bytes();
    for token in EXCLUDE_ASCII {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return false;
        }
    }
    const FACE_CJK: [&str; 6] = ["脸", "顔", "颜", "頬", "ほほ", "鼻"];
    const FACE_ASCII: [&[u8]; 4] = [b"skin_face", b"face", b"head", b"cheek"];
    if FACE_CJK.iter().any(|t| name.contains(t)) {
        return true;
    }
    for token in FACE_ASCII {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return true;
        }
    }
    false
}

/// 根据材质名与贴图名判定该材质是否应绘制外轮廓描边。
pub(crate) fn material_should_outline(material_name: &str, texture_path: &str) -> bool {
    !contains_no_outline_token(material_name) && !contains_no_outline_token(texture_path)
}

fn contains_no_outline_token(s: &str) -> bool {
    const ASCII_TOKENS: [&[u8]; 4] = [b"eye", b"mouth", b"pupil", b"iris"];
    const CJK_TOKENS: [&str; 6] = ["眼", "目", "眉", "口", "瞳", "まつげ"];
    if CJK_TOKENS.iter().any(|token| s.contains(token)) {
        return true;
    }
    let bytes = s.as_bytes();
    for token in ASCII_TOKENS {
        if bytes.len() >= token.len()
            && bytes.windows(token.len()).any(|w| w.eq_ignore_ascii_case(token))
        {
            return true;
        }
    }
    false
}
