//! `#[derive(ApiType)]`:Rust 没有运行时反射,由派生宏在编译期给出结构体的字段信息。
//!
//! 字段属性 `#[api(...)]`(对应 Go 版的结构体标签、Java 的 `@ApiModelProperty`):
//! `doc`、`desc`、`example`、`default`、`required`、`hidden`、`force`、`data_type`、`position`。
//! 没写 `doc` 时用 `///` 注释的第一行。结构体属性 `#[api(name = "…")]` 是模型显示名。
//! 序列化名按 serde 的 `rename` / `rename_all` / `skip*` / `flatten` 处理。

use proc_macro::TokenStream;
use proc_macro2::TokenStream as TokenStream2;
use quote::{quote, ToTokens};
use syn::{
    meta::ParseNestedMeta, parse_macro_input, spanned::Spanned, Attribute, Data, DeriveInput,
    Error, Expr, Fields, GenericParam, LitBool, LitInt, LitStr, Token,
};

#[proc_macro_derive(ApiType, attributes(api))]
pub fn derive_api_type(input: TokenStream) -> TokenStream {
    let input = parse_macro_input!(input as DeriveInput);
    expand(input)
        .unwrap_or_else(Error::into_compile_error)
        .into()
}

#[derive(Default)]
struct Renames {
    ser: Option<String>,
    de: Option<String>,
}

#[derive(Default)]
struct SerdeAttrs {
    rename: Renames,
    rename_all: Renames,
    skip_ser: bool,
    skip_de: bool,
    flatten: bool,
}

/// 读掉一个不关心的属性的值(`= expr` 或 `(...)`)。
fn discard(meta: &ParseNestedMeta) -> syn::Result<()> {
    if meta.input.peek(Token![=]) {
        meta.value()?.parse::<Expr>()?;
    } else if meta.input.peek(syn::token::Paren) {
        let content;
        syn::parenthesized!(content in meta.input);
        content.parse::<TokenStream2>()?;
    }
    Ok(())
}

/// `rename = "x"` 或 `rename(serialize = "a", deserialize = "b")`。
fn renames(meta: &ParseNestedMeta, out: &mut Renames) -> syn::Result<()> {
    if meta.input.peek(Token![=]) {
        let v = meta.value()?.parse::<LitStr>()?.value();
        out.ser = Some(v.clone());
        out.de = Some(v);
        return Ok(());
    }
    meta.parse_nested_meta(|m| {
        let v = m.value()?.parse::<LitStr>()?.value();
        if m.path.is_ident("serialize") {
            out.ser = Some(v);
        } else if m.path.is_ident("deserialize") {
            out.de = Some(v);
        }
        Ok(())
    })
}

fn serde_attrs(attrs: &[Attribute]) -> syn::Result<SerdeAttrs> {
    let mut out = SerdeAttrs::default();
    for a in attrs.iter().filter(|a| a.path().is_ident("serde")) {
        a.parse_nested_meta(|m| {
            if m.path.is_ident("rename") {
                renames(&m, &mut out.rename)
            } else if m.path.is_ident("rename_all") {
                renames(&m, &mut out.rename_all)
            } else if m.path.is_ident("skip") {
                out.skip_ser = true;
                out.skip_de = true;
                Ok(())
            } else if m.path.is_ident("skip_serializing") {
                out.skip_ser = true;
                Ok(())
            } else if m.path.is_ident("skip_deserializing") {
                out.skip_de = true;
                Ok(())
            } else if m.path.is_ident("flatten") {
                out.flatten = true;
                Ok(())
            } else {
                discard(&m)
            }
        })?;
    }
    Ok(out)
}

#[derive(Default)]
struct ApiAttrs {
    name: Option<String>,
    doc: Option<String>,
    desc: Option<String>,
    example: Option<String>,
    default: Option<String>,
    data_type: Option<String>,
    required: bool,
    hidden: bool,
    force: bool,
    position: i32,
}

fn flag(meta: &ParseNestedMeta) -> syn::Result<bool> {
    if meta.input.peek(Token![=]) {
        Ok(meta.value()?.parse::<LitBool>()?.value)
    } else {
        Ok(true)
    }
}

fn api_attrs(attrs: &[Attribute]) -> syn::Result<ApiAttrs> {
    let mut out = ApiAttrs::default();
    for a in attrs.iter().filter(|a| a.path().is_ident("api")) {
        a.parse_nested_meta(|m| {
            let text = |m: &ParseNestedMeta| -> syn::Result<Option<String>> {
                Ok(Some(m.value()?.parse::<LitStr>()?.value()))
            };
            if m.path.is_ident("name") {
                out.name = text(&m)?;
            } else if m.path.is_ident("doc") {
                out.doc = text(&m)?;
            } else if m.path.is_ident("desc") {
                out.desc = text(&m)?;
            } else if m.path.is_ident("example") {
                out.example = text(&m)?;
            } else if m.path.is_ident("default") {
                out.default = text(&m)?;
            } else if m.path.is_ident("data_type") {
                out.data_type = text(&m)?;
            } else if m.path.is_ident("required") {
                out.required = flag(&m)?;
            } else if m.path.is_ident("hidden") {
                out.hidden = flag(&m)?;
            } else if m.path.is_ident("force") {
                out.force = flag(&m)?;
            } else if m.path.is_ident("position") {
                out.position = m.value()?.parse::<LitInt>()?.base10_parse()?;
            } else {
                return Err(m.error("未知的 api 属性"));
            }
            Ok(())
        })?;
    }
    Ok(out)
}

fn doc_comment(attrs: &[Attribute]) -> Option<String> {
    attrs.iter().find_map(|a| {
        if !a.path().is_ident("doc") {
            return None;
        }
        let syn::Meta::NameValue(nv) = &a.meta else {
            return None;
        };
        let Expr::Lit(syn::ExprLit {
            lit: syn::Lit::Str(s),
            ..
        }) = &nv.value
        else {
            return None;
        };
        let s = s.value().trim().to_string();
        (!s.is_empty()).then_some(s)
    })
}

/// 与 serde 对字段名的 rename_all 一致(输入是 snake_case)。
fn apply_case(rule: Option<&str>, name: &str) -> String {
    let pascal = || {
        let mut out = String::new();
        let mut upper = true;
        for c in name.chars() {
            if c == '_' {
                upper = true;
            } else if upper {
                out.push(c.to_ascii_uppercase());
                upper = false;
            } else {
                out.push(c);
            }
        }
        out
    };
    match rule {
        Some("UPPERCASE") | Some("SCREAMING_SNAKE_CASE") => name.to_ascii_uppercase(),
        Some("PascalCase") => pascal(),
        Some("camelCase") => {
            let p = pascal();
            let mut chars = p.chars();
            match chars.next() {
                Some(f) => f.to_ascii_lowercase().to_string() + chars.as_str(),
                None => p,
            }
        }
        Some("kebab-case") => name.replace('_', "-"),
        Some("SCREAMING-KEBAB-CASE") => name.to_ascii_uppercase().replace('_', "-"),
        _ => name.to_string(),
    }
}

fn expand(input: DeriveInput) -> syn::Result<TokenStream2> {
    let ident = &input.ident;
    let mut generics = input.generics.clone();
    let mut type_params = Vec::new();
    for p in &mut generics.params {
        match p {
            GenericParam::Type(t) => {
                type_params.push(t.ident.clone());
                t.bounds.push(syn::parse_quote!(::csap_apidoc::ApiType));
            }
            GenericParam::Lifetime(l) => {
                return Err(Error::new(l.span(), "ApiType 不支持带生命周期参数的类型"))
            }
            GenericParam::Const(_) => {}
        }
    }
    let (impl_generics, ty_generics, where_clause) = generics.split_for_impl();
    let shape = shape_body(&input, &type_params)?;
    Ok(quote! {
        impl #impl_generics ::csap_apidoc::ApiType for #ident #ty_generics #where_clause {
            fn shape() -> ::csap_apidoc::Shape {
                #shape
            }
        }
    })
}

fn shape_body(input: &DeriveInput, type_params: &[syn::Ident]) -> syn::Result<TokenStream2> {
    let data = match &input.data {
        Data::Struct(s) => s,
        // 只有单元变体的枚举序列化成字符串,其他枚举结构不固定
        Data::Enum(e) => {
            return Ok(if e.variants.iter().all(|v| v.fields.is_empty()) {
                quote!(::csap_apidoc::Shape::Scalar("String"))
            } else {
                quote!(::csap_apidoc::Shape::Any)
            })
        }
        Data::Union(u) => return Err(Error::new(u.union_token.span, "ApiType 不支持 union")),
    };
    let fields = match &data.fields {
        Fields::Named(f) => &f.named,
        // newtype 与内层类型一致
        Fields::Unnamed(f) if f.unnamed.len() == 1 => {
            let ty = &f.unnamed[0].ty;
            return Ok(quote!(<#ty as ::csap_apidoc::ApiType>::shape()));
        }
        _ => return Ok(quote!(::csap_apidoc::Shape::Any)),
    };
    let container = serde_attrs(&input.attrs)?;
    let mut defs = Vec::new();
    for f in fields {
        let serde = serde_attrs(&f.attrs)?;
        if serde.skip_ser && serde.skip_de {
            continue;
        }
        let api = api_attrs(&f.attrs)?;
        let raw = f.ident.as_ref().expect("named field").to_string();
        let raw = raw.trim_start_matches("r#");
        let name = serde
            .rename
            .ser
            .clone()
            .unwrap_or_else(|| apply_case(container.rename_all.ser.as_deref(), raw));
        let request_name = serde
            .rename
            .de
            .clone()
            .unwrap_or_else(|| apply_case(container.rename_all.de.as_deref(), raw));
        let ty = &f.ty;
        let long_type = ty.to_token_stream().to_string().replace(' ', "");
        let value = api
            .doc
            .clone()
            .or_else(|| doc_comment(&f.attrs))
            .unwrap_or_default();
        let description = api.desc.clone().unwrap_or_else(|| value.clone());
        let example = api.example.unwrap_or_default();
        let default_value = api.default.unwrap_or_default();
        let data_type = match api.data_type {
            Some(d) => quote!(::core::option::Option::Some(#d)),
            None => quote!(::core::option::Option::None),
        };
        let (required, hidden, force, position) =
            (api.required, api.hidden, api.force, api.position);
        let (flatten, skip_ser, skip_de) = (serde.flatten, serde.skip_ser, serde.skip_de);
        defs.push(quote! {
            ::csap_apidoc::Field {
                name: #name,
                request_name: #request_name,
                ty: ::csap_apidoc::TypeInfo::of::<#ty>(),
                long_type: #long_type,
                value: #value,
                description: #description,
                example: #example,
                default_value: #default_value,
                data_type: #data_type,
                required: #required,
                hidden: #hidden,
                force: #force,
                position: #position,
                flatten: #flatten,
                skip_serialize: #skip_ser,
                skip_deserialize: #skip_de,
            }
        });
    }
    let name = input.ident.to_string();
    let title = match api_attrs(&input.attrs)?.name {
        Some(t) => quote!(::core::option::Option::Some(#t)),
        None => quote!(::core::option::Option::None),
    };
    Ok(quote! {
        ::csap_apidoc::Shape::Struct(::csap_apidoc::StructShape {
            id: ::std::any::TypeId::of::<Self>(),
            full_name: ::core::concat!(::core::module_path!(), "::", #name),
            name: ::csap_apidoc::generic_name(#name, &[#(<#type_params as ::csap_apidoc::ApiType>::shape()),*]),
            title: #title,
            fields: || ::std::vec![#(#defs),*],
        })
    })
}
