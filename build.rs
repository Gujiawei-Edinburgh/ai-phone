fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rerun-if-changed=examples/mac/Info.plist");
        println!("cargo:rustc-link-arg-examples=-Wl,-sectcreate,__TEXT,__info_plist,examples/mac/Info.plist");
    }
}
