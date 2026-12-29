//! 负责解析 VMD 动画文件。

use std::collections::HashMap;
use std::fs::File;
use std::io::{BufReader, Read, Seek};
use std::path::Path;

use byteorder::{LittleEndian, ReadBytesExt};
use glam::{Quat, Vec3};

use crate::morph::MorphManager;
use crate::skeleton::BoneManager;
use crate::{MmdError, Result};

use super::bezier_curve::BezierCurveCache;
use super::keyframe::{
    BoneKeyframe, CameraInterpolation, CameraKeyframe, IkKeyframe, MorphKeyframe,
};
use super::motion::Motion;
use super::motion_track::{
    BoneFrameTransform, BoneMotionTrack, CameraFrameTransform, CameraMotionTrack, IkMotionTrack,
    MorphMotionTrack, MotionTrack,
};

/// VMD 文件头
const VMD_HEADER_V1: &[u8] = b"Vocaloid Motion Data file";
const VMD_HEADER_V2: &[u8] = b"Vocaloid Motion Data 0002";

/// VMD 文件数据
#[derive(Debug, Clone)]
pub struct VmdFile {
    /// 模型名称
    pub model_name: String,
    /// Motion 数据
    pub motion: Motion,
}

impl VmdFile {
    /// 从文件路径加载 VMD
    pub fn load<P: AsRef<Path>>(path: P) -> Result<Self> {
        let file = File::open(path.as_ref()).map_err(MmdError::Io)?;
        let mut reader = BufReader::new(file);
        Self::load_from_reader(&mut reader)
    }

    /// 从字节切片加载 VMD
    pub fn load_from_bytes(bytes: &[u8]) -> Result<Self> {
        let mut reader = std::io::Cursor::new(bytes);
        Self::load_from_reader(&mut reader)
    }

    /// 从 Reader 加载 VMD
    pub fn load_from_reader<R: Read + Seek>(reader: &mut R) -> Result<Self> {
        // 读取头部
        let mut header = [0u8; 30];
        reader
            .read_exact(&mut header)
            .map_err(|e| MmdError::VmdParse(format!("Failed to read header: {}", e)))?;

        // 验证头部 (两个头部都是 25 字节)
        let is_v1 = header[..25] == VMD_HEADER_V1[..];
        let is_v2 = header[..25] == VMD_HEADER_V2[..];

        if !is_v1 && !is_v2 {
            return Err(MmdError::VmdParse("Invalid VMD header".to_string()));
        }

        // 读取模型名称 (20 字节)
        let mut model_name_bytes = [0u8; 20];
        reader
            .read_exact(&mut model_name_bytes)
            .map_err(|e| MmdError::VmdParse(format!("Failed to read model name: {}", e)))?;
        let model_name = decode_shift_jis(&model_name_bytes);

        let mut motion = Motion::new();

        // 读取骨骼关键帧
        let bone_keyframe_count = reader.read_u32::<LittleEndian>().map_err(|e| {
            MmdError::VmdParse(format!("Failed to read bone keyframe count: {}", e))
        })?;

        for _ in 0..bone_keyframe_count {
            let (name, keyframe) = read_bone_keyframe(reader)?;
            motion.insert_bone_keyframe(&name, keyframe);
        }

        // 读取 Morph 关键帧
        let morph_keyframe_count = reader.read_u32::<LittleEndian>().map_err(|e| {
            MmdError::VmdParse(format!("Failed to read morph keyframe count: {}", e))
        })?;

        for _ in 0..morph_keyframe_count {
            let (name, keyframe) = read_morph_keyframe(reader)?;
            motion.insert_morph_keyframe(&name, keyframe);
        }

        // 尝试读取相机、光照、阴影和 IK 数据
        // 这些数据可能不存在（较老的 VMD 文件），遇 EOF 立即停止防止畸形计数空转
        if let Ok(camera_count) = reader.read_u32::<LittleEndian>() {
            let mut truncated = false;
            // 解析相机关键帧 (每个 61 字节)
            for _ in 0..camera_count {
                match read_camera_keyframe(reader) {
                    Ok(keyframe) => motion.insert_camera_keyframe(keyframe),
                    Err(_) => {
                        truncated = true;
                        break;
                    }
                }
            }

            // 尝试读取光照数据
            if !truncated {
                if let Ok(light_count) = reader.read_u32::<LittleEndian>() {
                    // 跳过光照数据 (每个 28 字节)
                    for _ in 0..light_count {
                        let mut buf = [0u8; 28];
                        if reader.read_exact(&mut buf).is_err() {
                            truncated = true;
                            break;
                        }
                    }

                    // 尝试读取阴影数据（可能不存在）
                    if !truncated {
                        if let Ok(shadow_count) = reader.read_u32::<LittleEndian>() {
                            // 跳过阴影数据 (每个 9 字节)
                            for _ in 0..shadow_count {
                                let mut buf = [0u8; 9];
                                if reader.read_exact(&mut buf).is_err() {
                                    truncated = true;
                                    break;
                                }
                            }

                            // 尝试读取 IK 数据
                            if !truncated {
                                if let Ok(ik_count) = reader.read_u32::<LittleEndian>() {
                                    for _ in 0..ik_count {
                                        match read_ik_keyframe(reader) {
                                            Ok(ik_keyframes) => {
                                                for keyframe in ik_keyframes {
                                                    let ik_name = keyframe.ik_name.clone();
                                                    motion.insert_ik_keyframe(&ik_name, keyframe);
                                                }
                                            }
                                            Err(_) => break,
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Ok(Self { model_name, motion })
    }

    /// 获取最大帧数
    pub fn max_frame(&self) -> u32 {
        self.motion.duration()
    }
}

/// 读取骨骼关键帧
fn read_bone_keyframe<R: Read>(reader: &mut R) -> Result<(String, BoneKeyframe)> {
    // 骨骼名称 (15 字节)
    let mut name_bytes = [0u8; 15];
    reader
        .read_exact(&mut name_bytes)
        .map_err(|e| MmdError::VmdParse(format!("Failed to read bone name: {}", e)))?;
    let name = decode_shift_jis(&name_bytes);

    // 帧索引
    let frame_index = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read frame index: {}", e)))?;

    // 平移 (x, y, z)
    let tx = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read translation: {}", e)))?;
    let ty = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read translation: {}", e)))?;
    let tz = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read translation: {}", e)))?;

    // 旋转 (四元数 x, y, z, w)
    let rx = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read rotation: {}", e)))?;
    let ry = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read rotation: {}", e)))?;
    let rz = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read rotation: {}", e)))?;
    let rw = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read rotation: {}", e)))?;

    // 插值参数 (64 字节)
    let mut interpolation = [0u8; 64];
    reader
        .read_exact(&mut interpolation)
        .map_err(|e| MmdError::VmdParse(format!("Failed to read interpolation: {}", e)))?;

    // 提取插值参数
    // VMD 插值数据布局：每行 16 字节，共 4 行
    // 每行格式：X_x1, Y_x1, Z_x1, R_x1, X_y1, Y_y1, Z_y1, R_y1, ...
    let interpolation_x = [
        interpolation[0],
        interpolation[4],
        interpolation[8],
        interpolation[12],
    ];
    let interpolation_y = [
        interpolation[1],
        interpolation[5],
        interpolation[9],
        interpolation[13],
    ];
    let interpolation_z = [
        interpolation[2],
        interpolation[6],
        interpolation[10],
        interpolation[14],
    ];
    let interpolation_r = [
        interpolation[3],
        interpolation[7],
        interpolation[11],
        interpolation[15],
    ];

    // 坐标系转换：Z 轴和 W 分量反转（防护 NaN 与零四元数）
    let translation = Vec3::new(
        if tx.is_finite() { tx } else { 0.0 },
        if ty.is_finite() { ty } else { 0.0 },
        if tz.is_finite() { -tz } else { 0.0 },
    );
    let raw_orientation = Quat::from_xyzw(rx, ry, -rz, -rw);
    let orientation = if raw_orientation.is_finite() && raw_orientation.length_squared() > 1e-8 {
        raw_orientation.normalize()
    } else {
        Quat::IDENTITY
    };

    let keyframe = BoneKeyframe {
        frame_index,
        translation,
        orientation,
        interpolation_x,
        interpolation_y,
        interpolation_z,
        interpolation_r,
        is_physics_simulation_enabled: true,
    };

    Ok((name, keyframe))
}

/// 读取 Morph 关键帧
fn read_morph_keyframe<R: Read>(reader: &mut R) -> Result<(String, MorphKeyframe)> {
    // Morph 名称 (15 字节)
    let mut name_bytes = [0u8; 15];
    reader
        .read_exact(&mut name_bytes)
        .map_err(|e| MmdError::VmdParse(format!("Failed to read morph name: {}", e)))?;
    let name = decode_shift_jis(&name_bytes);

    // 帧索引
    let frame_index = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read frame index: {}", e)))?;

    // 权重
    let raw_weight = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read weight: {}", e)))?;
    let weight = if raw_weight.is_finite() {
        raw_weight
    } else {
        0.0
    };

    let keyframe = MorphKeyframe {
        frame_index,
        weight,
    };

    Ok((name, keyframe))
}

/// 读取 IK 关键帧
/// 每个 IK 帧包含帧索引、显示标志和多个 IK 信息
fn read_ik_keyframe<R: Read>(reader: &mut R) -> Result<Vec<IkKeyframe>> {
    // 帧索引
    let frame_index = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read IK frame index: {}", e)))?;

    // 显示标志 (1 字节)
    let _show = reader
        .read_u8()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read IK show flag: {}", e)))?;

    // IK 信息数量（设置上限防止恶意/损坏文件导致巨大预分配 OOM）
    const MAX_IK_INFO_COUNT: u32 = 4096;
    let ik_info_count = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read IK info count: {}", e)))?;
    if ik_info_count > MAX_IK_INFO_COUNT {
        return Err(MmdError::VmdParse(format!(
            "IK info count {} exceeds limit {}",
            ik_info_count, MAX_IK_INFO_COUNT
        )));
    }

    let mut keyframes = Vec::with_capacity((ik_info_count as usize).min(256));

    for _ in 0..ik_info_count {
        // IK 名称 (20 字节)
        let mut name_bytes = [0u8; 20];
        reader
            .read_exact(&mut name_bytes)
            .map_err(|e| MmdError::VmdParse(format!("Failed to read IK name: {}", e)))?;
        let ik_name = decode_shift_jis(&name_bytes);

        // 启用标志 (1 字节)
        let enabled = reader
            .read_u8()
            .map_err(|e| MmdError::VmdParse(format!("Failed to read IK enable flag: {}", e)))?
            != 0;

        keyframes.push(IkKeyframe::new(frame_index, ik_name, enabled));
    }

    Ok(keyframes)
}

/// 读取相机关键帧
/// VMD 相机数据: 61 字节/帧
///   frame_index (u32, 4B)
///   distance (f32, 4B)
///   look_at (Vec3, 12B)
///   angle (Vec3, 12B) — 欧拉角，弧度
///   interpolation (24B) — 6组4字节贝塞尔参数
///   fov (u32, 4B)
///   is_perspective (u8, 1B)
fn read_camera_keyframe<R: Read>(reader: &mut R) -> Result<CameraKeyframe> {
    // 帧索引
    let frame_index = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera frame index: {}", e)))?;

    // 距离
    let distance = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera distance: {}", e)))?;

    // 目标点 (look_at)
    let lx = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera look_at: {}", e)))?;
    let ly = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera look_at: {}", e)))?;
    let lz = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera look_at: {}", e)))?;

    // 角度（欧拉角，弧度）
    let ax = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera angle: {}", e)))?;
    let ay = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera angle: {}", e)))?;
    let az = reader
        .read_f32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera angle: {}", e)))?;

    // 插值参数 (24 字节 = 6组 * 4字节)
    // 顺序: X, Y, Z, Rotation, Distance, FOV
    let mut interp_raw = [0u8; 24];
    reader
        .read_exact(&mut interp_raw)
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera interpolation: {}", e)))?;

    let interpolation = CameraInterpolation {
        lookat_x: [interp_raw[0], interp_raw[1], interp_raw[2], interp_raw[3]],
        lookat_y: [interp_raw[4], interp_raw[5], interp_raw[6], interp_raw[7]],
        lookat_z: [interp_raw[8], interp_raw[9], interp_raw[10], interp_raw[11]],
        angle: [
            interp_raw[12],
            interp_raw[13],
            interp_raw[14],
            interp_raw[15],
        ],
        distance: [
            interp_raw[16],
            interp_raw[17],
            interp_raw[18],
            interp_raw[19],
        ],
        fov: [
            interp_raw[20],
            interp_raw[21],
            interp_raw[22],
            interp_raw[23],
        ],
    };

    // FOV (u32)
    let fov = reader
        .read_u32::<LittleEndian>()
        .map_err(|e| MmdError::VmdParse(format!("Failed to read camera fov: {}", e)))?
        as f32;

    // 是否透视 (u8)
    let is_perspective = reader.read_u8().map_err(|e| {
        MmdError::VmdParse(format!("Failed to read camera perspective flag: {}", e))
    })? == 0;

    // 保留 VMD 原始值（不做坐标系转换，由 compute_camera_transform 统一处理）
    let look_at = Vec3::new(lx, ly, lz);
    let angle = Vec3::new(ax, ay, az);

    Ok(CameraKeyframe {
        frame_index,
        look_at,
        angle,
        distance,
        fov,
        is_perspective,
        interpolation,
    })
}

/// 解码 Shift-JIS 字符串
fn decode_shift_jis(bytes: &[u8]) -> String {
    // 找到第一个 null 字节
    let end = bytes.iter().position(|&b| b == 0).unwrap_or(bytes.len());
    let bytes = &bytes[..end];

    // 使用 encoding_rs 解码
    let (decoded, _, _) = encoding_rs::SHIFT_JIS.decode(bytes);
    decoded.into_owned()
}

/// 预编译的 VMD 轨道 -> 模型索引绑定表（消除每帧 HashMap 查找与字符串比较）
#[derive(Debug, Clone, Default)]
pub struct VmdTrackBinding {
    /// `(bone_track_idx, bone_idx)`
    bone_map: Vec<(usize, usize)>,
    /// `(morph_track_idx, morph_idx)`
    morph_map: Vec<(usize, usize)>,
    /// `(ik_track_idx, ik_solver_idx)`
    ik_map: Vec<(usize, usize)>,
}

/// VMD 动画（运行时使用）
///
/// 内部使用紧凑 `Vec` 存储轨道并配合 `VmdTrackBinding`，播放热路径按连续下标访问，
/// 消除重复的 `HashMap` 查找与 IK 名称线性扫描。
#[derive(Debug, Clone)]
pub struct VmdAnimation {
    bone_tracks: Vec<(String, BoneMotionTrack)>,
    bone_name_to_idx: HashMap<String, usize>,
    morph_tracks: Vec<(String, MorphMotionTrack)>,
    morph_name_to_idx: HashMap<String, usize>,
    ik_tracks: Vec<(String, IkMotionTrack)>,
    camera_track: CameraMotionTrack,
    bezier_cache: BezierCurveCache,
    max_frame_cached: u32,
}

impl VmdAnimation {
    /// 从 VmdFile 创建
    pub fn from_vmd_file(vmd: VmdFile) -> Self {
        Self::from_motion(vmd.motion)
    }

    /// 从 Motion 数据直接创建（消费所有权，零轨道拷贝）
    pub fn from_motion(motion: Motion) -> Self {
        let max_frame_cached = motion.duration();
        let mut bone_tracks = Vec::with_capacity(motion.bone_tracks.len());
        let mut bone_name_to_idx = HashMap::with_capacity(motion.bone_tracks.len());
        for (name, track) in motion.bone_tracks {
            let idx = bone_tracks.len();
            bone_name_to_idx.insert(name.clone(), idx);
            bone_tracks.push((name, track));
        }

        let mut morph_tracks = Vec::with_capacity(motion.morph_tracks.len());
        let mut morph_name_to_idx = HashMap::with_capacity(motion.morph_tracks.len());
        for (name, track) in motion.morph_tracks {
            let idx = morph_tracks.len();
            morph_name_to_idx.insert(name.clone(), idx);
            morph_tracks.push((name, track));
        }

        let ik_tracks: Vec<(String, IkMotionTrack)> = motion.ik_tracks.into_iter().collect();

        Self {
            bone_tracks,
            bone_name_to_idx,
            morph_tracks,
            morph_name_to_idx,
            ik_tracks,
            camera_track: motion.camera_track,
            bezier_cache: BezierCurveCache::new(),
            max_frame_cached,
        }
    }

    /// 按名称获取骨骼轨道可变引用（用于 FBX 重定向姿态校正等加载期后处理）
    pub fn get_bone_track_mut(&mut self, name: &str) -> Option<&mut BoneMotionTrack> {
        let idx = *self.bone_name_to_idx.get(name)?;
        self.bone_tracks.get_mut(idx).map(|(_, track)| track)
    }

    /// 预编译当前动画轨道到指定模型的骨骼 / Morph / IK 索引映射
    pub fn compile_binding(
        &self,
        bone_manager: &BoneManager,
        morph_manager: &MorphManager,
    ) -> VmdTrackBinding {
        let mut bone_map = Vec::with_capacity(self.bone_tracks.len());
        for (track_idx, (bone_name, _)) in self.bone_tracks.iter().enumerate() {
            if let Some(bone_idx) = bone_manager.find_bone_by_name(bone_name) {
                bone_map.push((track_idx, bone_idx));
            }
        }

        let mut morph_map = Vec::with_capacity(self.morph_tracks.len());
        for (track_idx, (morph_name, _)) in self.morph_tracks.iter().enumerate() {
            if let Some(morph_idx) = morph_manager.find_morph_by_name(morph_name) {
                morph_map.push((track_idx, morph_idx));
            }
        }

        let mut ik_map = Vec::with_capacity(self.ik_tracks.len());
        for (track_idx, (ik_name, _)) in self.ik_tracks.iter().enumerate() {
            if let Some(solver_idx) = bone_manager.find_ik_solver_by_name(ik_name) {
                ik_map.push((track_idx, solver_idx));
            }
        }

        VmdTrackBinding {
            bone_map,
            morph_map,
            ik_map,
        }
    }

    /// 是否包含相机数据
    pub fn has_camera(&self) -> bool {
        !self.camera_track.is_empty()
    }

    /// 是否包含骨骼数据
    pub fn has_bones(&self) -> bool {
        !self.bone_tracks.is_empty()
    }

    /// 是否包含表情数据
    pub fn has_morphs(&self) -> bool {
        !self.morph_tracks.is_empty()
    }

    /// 合并另一个动画的骨骼和 Morph 数据
    pub fn merge(&mut self, other: &VmdAnimation) {
        for (name, track) in &other.bone_tracks {
            let idx = if let Some(&existing) = self.bone_name_to_idx.get(name) {
                existing
            } else {
                let new_idx = self.bone_tracks.len();
                self.bone_name_to_idx.insert(name.clone(), new_idx);
                self.bone_tracks.push((name.clone(), BoneMotionTrack::new()));
                new_idx
            };
            let entry = &mut self.bone_tracks[idx].1;
            for keyframe in track.keyframes.values() {
                entry.insert_keyframe(keyframe.clone());
            }
            self.max_frame_cached = self.max_frame_cached.max(entry.max_frame_index());
        }

        for (name, track) in &other.morph_tracks {
            let idx = if let Some(&existing) = self.morph_name_to_idx.get(name) {
                existing
            } else {
                let new_idx = self.morph_tracks.len();
                self.morph_name_to_idx.insert(name.clone(), new_idx);
                self.morph_tracks
                    .push((name.clone(), MorphMotionTrack::new()));
                new_idx
            };
            let entry = &mut self.morph_tracks[idx].1;
            for keyframe in track.keyframes.values() {
                entry.insert_keyframe(keyframe.clone());
            }
            self.max_frame_cached = self.max_frame_cached.max(entry.max_frame_index());
        }
    }

    /// 获取相机帧变换
    pub fn get_camera_transform(&self, frame: f32) -> CameraFrameTransform {
        let frame = frame.max(0.0);
        let frame_index = frame.floor() as u32;
        let amount = frame.fract();
        self.camera_track
            .seek_precisely(frame_index, amount, &self.bezier_cache)
    }

    /// 获取相机关键帧数量
    pub fn camera_keyframe_count(&self) -> u32 {
        self.camera_track.len() as u32
    }

    /// 从文件路径加载
    pub fn load<P: AsRef<Path>>(path: P) -> Result<Self> {
        let vmd = VmdFile::load(path)?;
        Ok(Self::from_vmd_file(vmd))
    }

    /// 从字节加载
    pub fn load_from_bytes(bytes: &[u8]) -> Result<Self> {
        let vmd = VmdFile::load_from_bytes(bytes)?;
        Ok(Self::from_vmd_file(vmd))
    }

    /// 获取最大帧数
    pub fn max_frame(&self) -> u32 {
        self.max_frame_cached
    }

    /// 获取骨骼帧变换
    pub fn get_bone_transform(
        &self,
        name: &str,
        frame_index: u32,
        amount: f32,
    ) -> BoneFrameTransform {
        if let Some(&idx) = self.bone_name_to_idx.get(name) {
            self.bone_tracks[idx]
                .1
                .seek_precisely(frame_index, amount, &self.bezier_cache)
        } else {
            BoneFrameTransform::default()
        }
    }

    /// 获取 Morph 权重
    pub fn get_morph_weight(&self, name: &str, frame_index: u32, amount: f32) -> f32 {
        if let Some(&idx) = self.morph_name_to_idx.get(name) {
            self.morph_tracks[idx]
                .1
                .seek_precisely(frame_index, amount, &self.bezier_cache)
        } else {
            0.0
        }
    }

    /// 评估动画并应用到骨骼和 Morph
    pub fn evaluate(
        &self,
        frame: f32,
        bone_manager: &mut BoneManager,
        morph_manager: &mut MorphManager,
    ) {
        self.evaluate_with_weight(frame, 1.0, bone_manager, morph_manager);
    }

    /// 使用预编译绑定表评估动画（热路径零 HashMap 查找、零字符串比较）
    pub fn evaluate_with_binding(
        &self,
        frame: f32,
        weight: f32,
        binding: &VmdTrackBinding,
        bone_manager: &mut BoneManager,
        morph_manager: &mut MorphManager,
    ) {
        self.evaluate_bones_and_ik_with_binding(frame, weight, binding, bone_manager);

        let frame = frame.max(0.0);
        let frame_index = frame.floor() as u32;
        let amount = frame.fract();
        for &(track_idx, morph_idx) in &binding.morph_map {
            let morph_weight = self.morph_tracks[track_idx]
                .1
                .seek_precisely(frame_index, amount, &self.bezier_cache);
            Self::apply_morph_weight(morph_manager, morph_idx, morph_weight, weight);
        }
    }

    /// 使用预编译绑定表仅评估骨骼与 IK 轨道（跳过 Morph 轨道写入）
    pub fn evaluate_bones_and_ik_with_binding(
        &self,
        frame: f32,
        weight: f32,
        binding: &VmdTrackBinding,
        bone_manager: &mut BoneManager,
    ) {
        let frame = frame.max(0.0);
        let frame_index = frame.floor() as u32;
        let amount = frame.fract();

        for &(track_idx, bone_idx) in &binding.bone_map {
            let raw = self.bone_tracks[track_idx]
                .1
                .seek_precisely(frame_index, amount, &self.bezier_cache);
            let translation = bone_manager.convert_vmd_translation(raw.translation);
            let orientation = bone_manager.convert_vmd_rotation(raw.orientation);
            Self::apply_bone_transform(bone_manager, bone_idx, translation, orientation, weight);
        }

        if weight >= 1.0 {
            for &(track_idx, solver_idx) in &binding.ik_map {
                let enabled = self.ik_tracks[track_idx].1.is_enabled_at(frame_index);
                bone_manager.set_ik_enabled(solver_idx, enabled);
            }
        }
    }

    #[inline]
    fn apply_bone_transform(
        bone_manager: &mut BoneManager,
        bone_idx: usize,
        translation: Vec3,
        orientation: Quat,
        weight: f32,
    ) {
        if weight >= 1.0 {
            bone_manager.set_bone_translation(bone_idx, translation);
            bone_manager.set_bone_rotation(bone_idx, orientation);
        } else if weight > 0.0 {
            if let Some(bone) = bone_manager.get_bone(bone_idx) {
                let blended_translation = bone.animation_translate.lerp(translation, weight);
                let blended_rotation = bone.animation_rotate.slerp(orientation, weight);
                bone_manager.set_bone_translation(bone_idx, blended_translation);
                bone_manager.set_bone_rotation(bone_idx, blended_rotation);
            }
        }
    }

    #[inline]
    fn apply_morph_weight(
        morph_manager: &mut MorphManager,
        morph_idx: usize,
        morph_weight: f32,
        weight: f32,
    ) {
        if weight >= 1.0 {
            morph_manager.set_morph_weight(morph_idx, morph_weight);
        } else if weight > 0.0 {
            let current = morph_manager.get_morph_weight(morph_idx);
            let blended = current + (morph_weight - current) * weight;
            morph_manager.set_morph_weight(morph_idx, blended);
        }
    }

    /// 带权重评估动画（直接遍历紧凑轨道 Vec，消除重复的动画侧 HashMap 查找）
    pub fn evaluate_with_weight(
        &self,
        frame: f32,
        weight: f32,
        bone_manager: &mut BoneManager,
        morph_manager: &mut MorphManager,
    ) {
        let frame = frame.max(0.0);
        let frame_index = frame.floor() as u32;
        let amount = frame.fract();

        for (bone_name, track) in &self.bone_tracks {
            if let Some(bone_idx) = bone_manager.find_bone_by_name(bone_name) {
                let raw = track.seek_precisely(frame_index, amount, &self.bezier_cache);
                let translation = bone_manager.convert_vmd_translation(raw.translation);
                let orientation = bone_manager.convert_vmd_rotation(raw.orientation);
                Self::apply_bone_transform(bone_manager, bone_idx, translation, orientation, weight);
            }
        }

        for (morph_name, track) in &self.morph_tracks {
            if let Some(morph_idx) = morph_manager.find_morph_by_name(morph_name) {
                let morph_weight = track.seek_precisely(frame_index, amount, &self.bezier_cache);
                Self::apply_morph_weight(morph_manager, morph_idx, morph_weight, weight);
            }
        }

        if weight >= 1.0 {
            for (ik_name, track) in &self.ik_tracks {
                let enabled = track.is_enabled_at(frame_index);
                bone_manager.set_ik_enabled_by_name(ik_name, enabled);
            }
        }
    }

    /// 检查是否包含骨骼轨道
    pub fn contains_bone_track(&self, name: &str) -> bool {
        self.bone_name_to_idx.contains_key(name)
    }

    /// 检查是否包含 Morph 轨道
    pub fn contains_morph_track(&self, name: &str) -> bool {
        self.morph_name_to_idx.contains_key(name)
    }

    /// 获取骨骼轨道名称列表
    pub fn bone_track_names(&self) -> Vec<String> {
        self.bone_tracks.iter().map(|(n, _)| n.clone()).collect()
    }

    /// 获取 Morph 轨道名称列表
    pub fn morph_track_names(&self) -> Vec<String> {
        self.morph_tracks.iter().map(|(n, _)| n.clone()).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::morph::{Morph, MorphType};
    use crate::skeleton::{BoneLink, IkConfig};

    fn build_test_rig() -> (BoneManager, MorphManager) {
        let mut bm = BoneManager::new();
        let mut root = BoneLink::new("センター".to_string());
        root.parent_index = -1;
        bm.add_bone(root);

        let mut ik_bone = BoneLink::new("左足ＩＫ".to_string());
        ik_bone.parent_index = 0;
        ik_bone.ik_config = Some(IkConfig {
            target_bone: 0,
            iterations: 4,
            limit_angle: 0.5,
            links: Vec::new(),
        });
        bm.add_bone(ik_bone);
        bm.build_hierarchy();

        let mut mm = MorphManager::new();
        let mut blink = Morph::new("まばたき".to_string(), MorphType::Vertex);
        blink.weight = 0.0;
        mm.add_morph(blink);
        (bm, mm)
    }

    #[test]
    fn compiled_binding_matches_evaluate_with_weight_for_bones_morphs_and_ik() {
        let mut motion = Motion::new();
        motion.insert_bone_keyframe(
            "センター",
            BoneKeyframe {
                frame_index: 0,
                translation: Vec3::new(0.0, 0.0, 0.0),
                orientation: Quat::IDENTITY,
                interpolation_x: [20, 20, 107, 107],
                interpolation_y: [20, 20, 107, 107],
                interpolation_z: [20, 20, 107, 107],
                interpolation_r: [20, 20, 107, 107],
                is_physics_simulation_enabled: true,
            },
        );
        motion.insert_bone_keyframe(
            "センター",
            BoneKeyframe {
                frame_index: 10,
                translation: Vec3::new(2.0, 4.0, -6.0),
                orientation: Quat::from_rotation_y(1.0),
                interpolation_x: [60, 10, 80, 120],
                interpolation_y: [20, 20, 107, 107],
                interpolation_z: [20, 20, 107, 107],
                interpolation_r: [30, 80, 90, 110],
                is_physics_simulation_enabled: true,
            },
        );
        motion.insert_bone_keyframe(
            "不存在骨骼",
            BoneKeyframe {
                frame_index: 5,
                translation: Vec3::ONE,
                orientation: Quat::IDENTITY,
                interpolation_x: [20, 20, 107, 107],
                interpolation_y: [20, 20, 107, 107],
                interpolation_z: [20, 20, 107, 107],
                interpolation_r: [20, 20, 107, 107],
                is_physics_simulation_enabled: true,
            },
        );
        motion.insert_morph_keyframe("まばたき", MorphKeyframe { frame_index: 0, weight: 0.0 });
        motion.insert_morph_keyframe("まばたき", MorphKeyframe { frame_index: 10, weight: 1.0 });
        motion.insert_ik_keyframe("左足ＩＫ", IkKeyframe::new(0, "左足ＩＫ".to_string(), true));
        motion.insert_ik_keyframe("左足ＩＫ", IkKeyframe::new(6, "左足ＩＫ".to_string(), false));

        let anim = VmdAnimation::from_motion(motion);
        let (mut bm_ref, mut mm_ref) = build_test_rig();
        let (mut bm_opt, mut mm_opt) = build_test_rig();
        let binding = anim.compile_binding(&bm_opt, &mm_opt);

        for (frame, weight) in [(0.0_f32, 1.0_f32), (3.4, 1.0), (6.0, 1.0), (7.5, 0.4), (10.0, 1.0), (2.2, 1.0)] {
            anim.evaluate_with_weight(frame, weight, &mut bm_ref, &mut mm_ref);
            anim.evaluate_with_binding(frame, weight, &binding, &mut bm_opt, &mut mm_opt);

            let b_ref = bm_ref.get_bone(0).unwrap();
            let b_opt = bm_opt.get_bone(0).unwrap();
            assert!((b_ref.animation_translate - b_opt.animation_translate).length() < 1e-6);
            assert!(b_ref.animation_rotate.dot(b_opt.animation_rotate).abs() > 1.0 - 1e-6);
            assert!((mm_ref.get_morph_weight(0) - mm_opt.get_morph_weight(0)).abs() < 1e-6);

            let solver_ref = bm_ref.find_ik_solver_by_name("左足ＩＫ").unwrap();
            let solver_opt = bm_opt.find_ik_solver_by_name("左足ＩＫ").unwrap();
            assert_eq!(solver_ref, solver_opt);
        }

        // get_bone_track_mut 可用于加载期姿态校正
        let mut anim_mut = anim.clone();
        assert!(anim_mut.get_bone_track_mut("センター").is_some());
        assert!(anim_mut.get_bone_track_mut("缺失").is_none());
        assert_eq!(anim_mut.max_frame(), 10);
    }
}
