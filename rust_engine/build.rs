// 负责配置并编译 Bullet3 原生物理依赖。
/// Bullet3 C++ 编译脚本
///
/// 使用 cc crate 编译 Bullet3 源码和 C Wrapper，
/// 生成静态库链接到 Rust cdylib。
fn main() {
    let bullet3_dir = "deps/bullet3/src";
    let wrapper_dir = "bullet_wrapper";

    // 收集所有 Bullet3 .cpp 文件
    let mut cpp_files: Vec<String> = Vec::new();

    // LinearMath（排除 TaskScheduler 线程相关文件，我们不需要多线程物理）
    for entry in std::fs::read_dir(format!("{}/LinearMath", bullet3_dir)).unwrap() {
        let path = entry.unwrap().path();
        if path.extension().is_some_and(|e| e == "cpp") {
            cpp_files.push(path.to_string_lossy().into_owned());
        }
    }

    // BulletCollision 子目录
    let collision_subdirs = [
        "BroadphaseCollision",
        "CollisionDispatch",
        "CollisionShapes",
        "NarrowPhaseCollision",
        "Gimpact",
    ];
    for subdir in &collision_subdirs {
        let dir = format!("{}/BulletCollision/{}", bullet3_dir, subdir);
        if let Ok(entries) = std::fs::read_dir(&dir) {
            for entry in entries {
                let path = entry.unwrap().path();
                if path.extension().is_some_and(|e| e == "cpp") {
                    cpp_files.push(path.to_string_lossy().into_owned());
                }
            }
        }
    }

    // BulletDynamics 子目录
    let dynamics_subdirs = [
        "Character",
        "ConstraintSolver",
        "Dynamics",
        "Featherstone",
        "MLCPSolvers",
        "Vehicle",
    ];
    for subdir in &dynamics_subdirs {
        let dir = format!("{}/BulletDynamics/{}", bullet3_dir, subdir);
        if let Ok(entries) = std::fs::read_dir(&dir) {
            for entry in entries {
                let path = entry.unwrap().path();
                if path.extension().is_some_and(|e| e == "cpp") {
                    cpp_files.push(path.to_string_lossy().into_owned());
                }
            }
        }
    }

    // 排除依赖缺失头文件的源文件
    let exclude_files: &[&str] = &[
        "btCollisionWorldImporter",
        "btSerializer64", // 64位序列化，不需要
    ];
    cpp_files.retain(|f| !exclude_files.iter().any(|ex| f.contains(ex)));

    // C Wrapper
    cpp_files.push(format!("{}/bw_api.cpp", wrapper_dir));

    // 编译 Bullet3 + C Wrapper
    let mut build = cc::Build::new();
    build
        .cpp(true)
        .include(bullet3_dir)
        .include(wrapper_dir)
        .define("BT_NO_PROFILE", None)
        .define("BT_THREADSAFE", "1")
        .warnings(false)
        .opt_level(3);

    // 平台特定设置
    let target = std::env::var("TARGET").unwrap_or_default();
    if target.contains("msvc") {
        build.flag("/EHsc"); // C++ 异常处理
        build.flag("/std:c++17");
    } else {
        build.flag("-std=c++17");
        build.flag("-fno-exceptions");
        build.flag("-fno-rtti");
    }

    for file in &cpp_files {
        build.file(file);
    }

    build.compile("bullet3");

    // 告知 cargo 链接静态库
    println!("cargo:rustc-link-lib=static=bullet3");

    // MSVC 需要链接 C++ 运行时
    if target.contains("msvc") {
        // cc crate 自动处理
    } else if target.contains("apple") {
        println!("cargo:rustc-link-lib=c++");
    } else {
        println!("cargo:rustc-link-lib=stdc++");
    }

    // 编译裁剪版 libjuice（纯 C99，开启 NO_SERVER 剔除内建服务端，零外部依赖）
    let juice_dir = "deps/libjuice";
    let mut juice_files: Vec<String> = Vec::new();
    for entry in std::fs::read_dir(format!("{}/src", juice_dir)).unwrap() {
        let path = entry.unwrap().path();
        if path.extension().is_some_and(|e| e == "c") {
            let name = path.file_name().unwrap().to_string_lossy();
            if name != "server.c" {
                juice_files.push(path.to_string_lossy().into_owned());
            }
        }
    }
    let mut juice_build = cc::Build::new();
    juice_build
        .include(format!("{}/include", juice_dir))
        .include(format!("{}/include/juice", juice_dir))
        .include(format!("{}/src", juice_dir))
        .define("JUICE_STATIC", None)
        .define("NO_SERVER", None)
        .warnings(false)
        .opt_level(3);
    if target.contains("windows") {
        juice_build.define("WIN32_LEAN_AND_MEAN", None);
        if target.contains("msvc") {
            juice_build.flag("/std:c11");
        }
    } else {
        juice_build.flag("-std=gnu99");
        juice_build.define("_GNU_SOURCE", None);
    }
    for file in &juice_files {
        juice_build.file(file);
    }
    juice_build.compile("juice_static");
    println!("cargo:rustc-link-lib=static=juice_static");
    if target.contains("windows") {
        println!("cargo:rustc-link-lib=ws2_32");
        println!("cargo:rustc-link-lib=bcrypt");
    } else if !target.contains("android") {
        println!("cargo:rustc-link-lib=pthread");
    }

    // 重新编译条件
    println!("cargo:rerun-if-changed={wrapper_dir}");
    println!("cargo:rerun-if-changed={bullet3_dir}");
    println!("cargo:rerun-if-changed={juice_dir}");
}
