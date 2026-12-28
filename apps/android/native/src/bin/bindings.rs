/// 只在开发机上运行绑定生成器，不把命令行工具打进应用。
fn main() {
    uniffi::uniffi_bindgen_main();
}
