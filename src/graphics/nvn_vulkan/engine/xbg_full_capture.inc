// Included by xbg_probe.inc after ProbeState. Explicit Honor D/E/F/G only.
// All copies are recorded on the draw's command buffer. Independent destinations
// survive slot retirement; only present waits/invalidates/writes them to disk.
// No fence may retire transient descriptors or indirect arguments inside draw().
struct FullBufferRequest {
    Buffer source;uint64_t offset=0,bytes=0,extent=0;std::string role;bool writable=false;
};
struct FullImageRequest {
    std::shared_ptr<Image> owner;Image *image=nullptr;std::array<uint32_t,9> view{};
    VkImageView handle{};std::string role;bool writable=false;
};
struct FullReadback {
    std::shared_ptr<OwnedIndirectBuffer> owned;std::string label;size_t offset=0,bytes=0;unsigned event=0;
};
struct AirshipTexelInput {
    Buffer buffer;uint64_t offset=0,guest=0,bytes=0;VkFormat format=VK_FORMAT_UNDEFINED;unsigned binds=0,alternates=0;
};
struct FullCapture {
    unsigned family=0,seen=0,selected=0,issued=0,missing=0,queued=0,written=0;bool target=false;
    unsigned compute_seen=0,compute_issued=0,attachment_pass=0,terrain_depth_draws=0;
    bool depth_prefix_closed=false;
    std::array<AirshipTexelInput,3> patch_texels{};
    std::array<std::vector<AirshipTexelInput>,3> patch_ranges{};
    std::vector<FullImageRequest> patch_images;
    std::array<std::vector<AirshipTexelInput>,2> patch_geometry{};
    uint64_t reserved=0;std::vector<FullBufferRequest> buffers;std::vector<FullImageRequest> images;
    std::vector<FullReadback> pending;
    std::map<std::vector<uint64_t>,std::string> saved_images;
} full_capture;
std::shared_ptr<Image> probe_keep(Image &im);
constexpr unsigned airship_buffer_capture=3;
constexpr unsigned airship_attachment_capture=4;
bool probe_full(){
    if(full_capture.family==airship_attachment_capture)
        return capture.full && capture.observer_trace && stats.presents.load()+1==capture.frame;
    return full_capture.family && probe_is_active();
}
bool probe_full_target(){return probe_full() && full_capture.target;}

void full_dispatch_begin(){
    auto &capture_state=full_capture;
    capture_state.target=false;
    if(capture_state.family!=airship_buffer_capture || !state.shader[5])return;
    const auto &key=state.shader[5]->key;
    const unsigned bit=key=="3170847483da87c5"?1u:key=="2821e3f501f9f32d"?2u:
        key=="5e16585480bbc394"?4u:key=="4885572240c3ad2d"?8u:0u;
    if(!bit || (capture_state.compute_seen&bit))return;
    capture_state.compute_seen|=bit;
    capture_state.target=true;
    capture_state.buffers.clear();
    capture.events=++probe.groups;
    capture_log("FULL_COMPUTE event=%u frame=%llu shader=%s slotGeneration=%llu",
        capture.events,(unsigned long long)capture.frame,key.c_str(),(unsigned long long)slot_serial);
    for(const auto &binding:state.shader[5]->bindings){
        if(binding.source!=XBG_SOURCE_STORAGE || binding.count!=1 || binding.slot>=16)continue;
        const auto range=state.sb[nvn_stage[5]][binding.slot];
        capture_log("FULL_COMPUTE_GUEST event=%u binding=%u address=%#llx bytes=%llu",
            capture.events,binding.binding,(unsigned long long)range.address,(unsigned long long)range.size);
    }
}
unsigned full_shader_pair(const std::string &vs,const std::string &fs,unsigned family){
    if(family==1){
        if(vs=="db5f1e2dd1c9ef3d" && fs=="c0adc062e4b8e8fa")return 1;
        if(vs=="41a5a80e5242a26c" && fs=="b7dd0f48aea00196")return 2;
    }else if(family==2){
        if(vs=="085afbc955a0744f" && fs=="0066ad2ea935247d")return 1;
        if(vs=="632c207422d773c5" && fs=="17ab021c45c63390")return 2;
    }return 0;
}
bool probe_shader_requested(const std::string &key){
    const char *tablet=getenv("FFRS_PROFILE_TABLET");if(!tablet || tablet[0]!='1' || (!probe.waiting && !capture.full))return false;
    static const char *keys[]={"db5f1e2dd1c9ef3d","c0adc062e4b8e8fa","41a5a80e5242a26c","b7dd0f48aea00196",
        "085afbc955a0744f","0066ad2ea935247d","632c207422d773c5","17ab021c45c63390"};
    for(const char *k:keys)if(key==k)return true;return false;
}
void full_missing(const std::string &role,const char *reason){
    ++full_capture.missing;capture_log("FULL_MISSING event=%u role=%s reason=%s",capture.events,role.c_str(),reason);
}
bool full_reserve(uint64_t n,const std::string &role){
    constexpr uint64_t limit=256ull*1024*1024;
    auto &f=full_capture;
    if(!n || f.pending.size()>=2048 || capture.bytes>limit || f.reserved>limit-capture.bytes || n>limit-capture.bytes-f.reserved){full_missing(role,"bounded-capture-budget");return false;}
    f.reserved+=n;return true;
}
uint64_t full_buffer_extent(const Buffer &b){
    // allocation_size is VkMemory's bound, NOT the VkBuffer's legal extent.
    for(auto &s:active_slots())for(Arena *a:{&s.stream,&s.readback})for(auto &c:a->chunks)if(c.buffer==b.buffer)return c.size;
    for(auto &a:texel_arena)for(auto &c:a.chunks)if(c.buffer==b.buffer)return c.size;
    for(auto &c:static_arena.chunks)if(c.buffer==b.buffer)return c.size;
    return b.offset<=UINT64_MAX-b.size?b.offset+b.size:0; // conservative valid view end
}
void probe_full_buffer(const std::string &shader,unsigned stage,unsigned binding,unsigned element,
                       const Buffer &b,uint64_t offset,uint64_t bytes,VkFormat format,bool writable){
    if(!probe_full_target())return;
    if(full_capture.family==airship_buffer_capture &&
       (stage!=5 || (binding!=5 && binding!=11 && binding!=17 && binding!=23 && binding!=29 && binding!=35 && binding!=41)))return;
    std::string role="s"+std::to_string(stage)+"b"+std::to_string(binding)+"e"+std::to_string(element);
    if(full_capture.family==airship_buffer_capture && bytes>1024u*1024u){
        full_missing(role,"airship-binding-over-1mib");
        return;
    }
    capture_log("FULL_BUFFER_BIND event=%u shader=%s stage=%u binding=%u element=%u buffer=%p memory=%p offset=%llu range=%llu format=%u writable=%u slotGeneration=%llu role=%s",
        capture.events,shader.c_str(),stage,binding,element,(void*)b.buffer,(void*)b.memory,(unsigned long long)offset,(unsigned long long)bytes,unsigned(format),unsigned(writable),(unsigned long long)slot_serial,role.c_str());
    full_capture.buffers.push_back({b,offset,bytes,full_buffer_extent(b),role,writable});
}
void full_host_barrier(VkCommandBuffer cmd,const Buffer &b){
    VkBufferMemoryBarrier host{VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER};host.srcAccessMask=VK_ACCESS_TRANSFER_WRITE_BIT;host.dstAccessMask=VK_ACCESS_HOST_READ_BIT;
    host.srcQueueFamilyIndex=host.dstQueueFamilyIndex=VK_QUEUE_FAMILY_IGNORED;host.buffer=b.buffer;host.offset=0;host.size=b.size;
    vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_HOST_BIT,0,0,nullptr,1,&host,0,nullptr);
}
void full_buffer_copy(VkCommandBuffer cmd,const FullBufferRequest &r,const char *phase){
    const std::string label="full-g"+std::to_string(capture.events)+"-"+phase+"-"+r.role;
    XbgCaptureBufferCopy plan{};
    if(!xbg_capture_buffer_copy(r.offset,r.bytes,r.extent,256ull*1024*1024,plan)){full_missing(label,"buffer-copy-range-or-alignment");return;}
    if(!full_reserve(plan.copy_bytes,label))return;
    auto dst=std::make_shared<OwnedIndirectBuffer>(size_t(plan.copy_bytes));
    VkMemoryBarrier before{VK_STRUCTURE_TYPE_MEMORY_BARRIER};before.srcAccessMask=VK_ACCESS_MEMORY_WRITE_BIT|VK_ACCESS_HOST_WRITE_BIT;before.dstAccessMask=VK_ACCESS_TRANSFER_READ_BIT;
    vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT|VK_PIPELINE_STAGE_HOST_BIT,VK_PIPELINE_STAGE_TRANSFER_BIT,0,1,&before,0,nullptr,0,nullptr);
    VkBufferCopy copy{plan.source_offset,0,plan.copy_bytes};vkCmdCopyBuffer(cmd,r.source.buffer,dst->view.buffer,1,&copy);full_host_barrier(cmd,dst->view);
    // Subsequent shader/vertex/indirect accesses retain their original source.
    VkMemoryBarrier after{VK_STRUCTURE_TYPE_MEMORY_BARRIER};after.srcAccessMask=VK_ACCESS_TRANSFER_READ_BIT;after.dstAccessMask=VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT;
    vkCmdPipelineBarrier(cmd,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,0,1,&after,0,nullptr,0,nullptr);
    capture_log("FULL_BUFFER_COPY event=%u phase=%s role=%s label=%s buffer=%p offset=%llu range=%llu actualExtent=%llu copyOffset=%llu copyBytes=%llu validOffset=%llu slotGeneration=%llu",
        capture.events,phase,r.role.c_str(),label.c_str(),(void*)r.source.buffer,(unsigned long long)r.offset,(unsigned long long)r.bytes,(unsigned long long)r.extent,(unsigned long long)plan.source_offset,(unsigned long long)plan.copy_bytes,(unsigned long long)plan.valid_offset,(unsigned long long)slot_serial);
    full_capture.pending.push_back({dst,label,size_t(plan.valid_offset),size_t(plan.valid_bytes),capture.events});++full_capture.queued;
}
void full_airship_texel(const char *shader,unsigned binding,const Buffer &buffer,uint64_t offset,
                      uint64_t guest,uint64_t bytes,VkFormat format){
    auto &f=full_capture;
    if(f.attachment_pass<166 || f.attachment_pass>167 || f.depth_prefix_closed || !shader ||
       (binding!=6 && binding!=12 && binding!=18) || strcmp(shader,"5b9f1e0a7226d10b")!=0)return;
    if(f.attachment_pass==167){
        auto &ranges=f.patch_ranges[binding/6-1];
        auto found=std::find_if(ranges.begin(),ranges.end(),[&](const auto &r){
            return r.buffer.buffer==buffer.buffer && r.offset==offset && r.guest==guest && r.bytes==bytes && r.format==format;
        });
        const auto index=unsigned(found-ranges.begin());
        if(found==ranges.end()){
            if(ranges.size()>=16){full_missing("patch-texel","too-many-bound-ranges");return;}
            ranges.push_back({buffer,offset,guest,bytes,format,1,0});
        }else{
            ++found->binds;
        }
        capture_log("AIRSHIP_PATCH_BIND ordinal=%llu binding=%u range=%u", (unsigned long long)stats.draws.load(),binding,index);
        return;
    }
    auto &input=f.patch_texels[binding/6-1];
    if(!input.binds)input={buffer,offset,guest,bytes,format,0,0};
    ++input.binds;
    if(input.buffer.buffer!=buffer.buffer || input.offset!=offset || input.guest!=guest ||
       input.bytes!=bytes || input.format!=format)++input.alternates;
}
void full_airship_uniform(uint64_t address,size_t bytes,const Buffer &source){
    auto &f=full_capture;
    if(f.attachment_pass!=168 || f.depth_prefix_closed || !state.shader[0] || state.shader[4] ||
       state.shader[0]->key!="5b9f1e0a7226d10b" || !source.mapped || bytes>source.size)return;
    for(const auto &binding:state.shader[0]->bindings){
        if(binding.source!=XBG_SOURCE_UNIFORM || binding.slot>=16 ||
           state.ub[nvn_stage[0]][binding.slot].address!=address)continue;
        uint64_t selected=1469598103934665603ull,guest=selected;
        unsigned lanes=0;
        // Compare precisely the projection lanes used by 5b9. b42's 269.x
        // is the frame counter, while this shader accesses only 269.z.
        for(unsigned slot:{0u,1u,2u,3u,4u,5u,6u,7u,8u,64u,65u,66u,84u,85u,269u}){
            if(binding.binding==42 && slot>3 && slot<64)continue;
            if(binding.binding!=42 && slot>8)continue;
            for(unsigned lane=0;lane<4;++lane){
                if(binding.binding==42 && ((slot==269 && lane!=2) || (slot>=64 && slot<269 && lane==3)))continue;
                const size_t offset=size_t(slot)*16+lane*4;
                if(offset+4>bytes)continue;
                uint32_t a,b;
                memcpy(&a,static_cast<const uint8_t*>(source.mapped)+offset,4);
                memcpy(&b,reinterpret_cast<const uint8_t*>(address)+offset,4);
                selected=(selected^a)*1099511628211ull;
                guest=(guest^b)*1099511628211ull;
                ++lanes;
            }
        }
        capture_log("AIRSHIP_PATCH_UNIFORM ordinal=%llu binding=%u guest=%#llx offset=%llu lanes=%u hash=%016llx guestHash=%016llx",
            (unsigned long long)stats.draws.load(),binding.binding,(unsigned long long)address,
            (unsigned long long)source.offset,lanes,(unsigned long long)selected,(unsigned long long)guest);
    }
}
void full_airship_geometry(const Buffer &buffer,uint64_t guest,unsigned kind){
    auto &ranges=full_capture.patch_geometry[kind];
    auto found=std::find_if(ranges.begin(),ranges.end(),[&](const auto &r){
        return r.buffer.buffer==buffer.buffer && r.offset==buffer.offset && r.guest==guest && r.bytes==buffer.size;
    });
    const auto index=unsigned(found-ranges.begin());
    if(found==ranges.end()){
        if(ranges.size()>=16){full_missing("patch-geometry","too-many-bound-ranges");return;}
        ranges.push_back({buffer,buffer.offset,guest,buffer.size,VK_FORMAT_UNDEFINED,1,0});
    }else{
        ++found->binds;
    }
    capture_log("AIRSHIP_PATCH_GEOMETRY ordinal=%llu kind=%u range=%u",(unsigned long long)stats.draws.load(),kind,index);
}
void full_dispatch_copies(VkCommandBuffer command,bool after){
    if(full_capture.family!=airship_buffer_capture || !probe_full_target())return;
    if(!after){
        if(full_capture.buffers.empty())full_missing("compute-bindings","descriptor-capture-empty");
        end_open_pass();
    }
    for(const auto &binding:full_capture.buffers){
        if(!after || binding.writable)
            full_buffer_copy(command,binding,after?"compute-after":"compute-before");
    }
    if(after){
        ++full_capture.compute_issued;
        full_capture.target=false;
        full_capture.buffers.clear();
    }
}
bool full_image_request(Image &canonical,VkImageView view,const std::string &role,bool writable,FullImageRequest &out){
    Image *actual=&canonical;auto owner=probe_keep(canonical);
    auto found=actual->views.end();for(auto it=actual->views.begin();it!=actual->views.end();++it)if(it->second==view){found=it;break;}
    if(found==actual->views.end() && canonical.filtered){actual=canonical.filtered.get();found=actual->views.end();for(auto it=actual->views.begin();it!=actual->views.end();++it)if(it->second==view){found=it;break;}}
    if(!owner || found==actual->views.end()){full_missing(role,"actual-view-or-owner-not-found");return false;}
    out={owner,actual,found->first,view,role,writable};return true;
}
void full_airship_height(Image &image,const VkDescriptorImageInfo &info){
    auto &f=full_capture;
    if(f.attachment_pass!=167 || f.depth_prefix_closed || !state.shader[0] || state.shader[4] ||
       state.shader[0]->key!="5b9f1e0a7226d10b")return;
    auto found=std::find_if(f.patch_images.begin(),f.patch_images.end(),[&](const auto &r){return r.handle==info.imageView;});
    const auto index=unsigned(found-f.patch_images.begin());
    if(found==f.patch_images.end()){
        if(f.patch_images.size()>=80){full_missing("patch-b24","too-many-height-views");return;}
        FullImageRequest request;
        if(!full_image_request(image,info.imageView,"patch-b24-r"+std::to_string(index),false,request))return;
        f.patch_images.push_back(std::move(request));
    }
    capture_log("AIRSHIP_PATCH_IMAGE ordinal=%llu range=%u serial=%llu view=%p sampler=%p layout=%u",
        (unsigned long long)stats.draws.load(),index,(unsigned long long)image.source.serial,
        (void*)info.imageView,(void*)info.sampler,unsigned(info.imageLayout));
}
void full_airship_height_copy(VkCommandBuffer cmd,const FullImageRequest &request){
    Image &im=*request.image;
    const auto &view=request.view;
    if(im.samples!=VK_SAMPLE_COUNT_1_BIT || im.layout==VK_IMAGE_LAYOUT_UNDEFINED ||
       !(im.usage&VK_IMAGE_USAGE_TRANSFER_SRC_BIT) || im.create.imageType!=VK_IMAGE_TYPE_2D ||
       view[6]!=VK_IMAGE_ASPECT_COLOR_BIT || im.bpp!=4 || view[3]!=1 || view[2]>=im.layers ||
       view[0]>=im.levels || !view[1] || view[1]>im.levels-view[0] || view[1]>32){
        full_missing(request.role,"height-view-shape");
        return;
    }
    constexpr uint64_t limit=8ull*1024*1024;
    std::array<VkBufferImageCopy,32> regions{};
    uint64_t bytes=0;
    for(unsigned i=0;i<view[1];++i){
        const auto mip=view[0]+i;
        const auto w=std::max(1u,im.width>>mip),h=std::max(1u,im.height>>mip);
        XbgCaptureLayout layout{};
        if(!xbg_capture_layout(uint32_t(im.fmt),VK_IMAGE_ASPECT_COLOR_BIT,w,h,1,im.bpp,limit,layout) ||
           layout.block_width!=1 || layout.block_height!=1 || layout.block_bytes!=4 || layout.bytes>limit-bytes){
            full_missing(request.role,"height-view-budget");
            return;
        }
        auto &region=regions[i];
        region.bufferOffset=bytes;
        region.imageSubresource={VK_IMAGE_ASPECT_COLOR_BIT,mip,view[2],1};
        region.imageExtent={w,h,1};
        bytes+=layout.bytes;
    }
    const auto label="height-g"+std::to_string(capture.events)+"-"+request.role;
    if(!full_reserve(bytes,label))return;
    auto dst=std::make_shared<OwnedIndirectBuffer>(size_t(bytes));
    const auto original=im.layout;
    im.transition(cmd,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    vkCmdCopyImageToBuffer(cmd,im.image,im.layout,dst->view.buffer,view[1],regions.data());
    full_host_barrier(cmd,dst->view);
    im.transition(cmd,original);
    capture_log("AIRSHIP_HEIGHT_COPY event=%u role=%s label=%s serial=%llu fmt=%u viewFormat=%u baseMip=%u levels=%u layer=%u width=%u height=%u bytes=%llu version=%llu",
        capture.events,request.role.c_str(),label.c_str(),(unsigned long long)im.source.serial,unsigned(im.fmt),
        view[4],view[0],view[1],view[2],regions[0].imageExtent.width,regions[0].imageExtent.height,
        (unsigned long long)bytes,(unsigned long long)im.content_version);
    full_capture.pending.push_back({dst,label,0,size_t(bytes),capture.events});
    ++full_capture.queued;
}
void probe_full_image(Image &im,VkImageView view,unsigned stage,unsigned binding,unsigned element,bool writable,const std::string &shader){
    if(!probe_full_target() || full_capture.family==airship_buffer_capture)return;FullImageRequest r;
    const std::string role="s"+std::to_string(stage)+"b"+std::to_string(binding)+"e"+std::to_string(element);
    if(!full_image_request(im,view,role,writable,r))return;
    const auto &k=r.view;Image &a=*r.image;
    capture_log("FULL_IMAGE_BIND event=%u shader=%s stage=%u binding=%u element=%u role=%s serial=%llu image=%p memory=%p view=%p format=%u viewFormat=%u viewType=%u aspects=%u mip=%u levels=%u layer=%u layers=%u swizzle=%#x usage=%u writable=%u version=%llu epoch=%llu writer=%llu site=%u",
        capture.events,shader.c_str(),stage,binding,element,role.c_str(),(unsigned long long)im.source.serial,(void*)a.image,(void*)a.memory,(void*)view,unsigned(a.fmt),k[4],k[5],k[6],k[0],k[1],k[2],k[3],k[8],k[7],unsigned(writable),(unsigned long long)a.content_version,(unsigned long long)a.provenance_epoch,(unsigned long long)a.provenance_writer,a.provenance_write_site);
    full_capture.images.push_back(std::move(r));
}
void full_image_copy(VkCommandBuffer cmd,const FullImageRequest &r,const char *phase){
    Image &im=*r.image;const auto &k=r.view;
    if(im.samples!=VK_SAMPLE_COUNT_1_BIT || im.layout==VK_IMAGE_LAYOUT_UNDEFINED || !(im.usage&VK_IMAGE_USAGE_TRANSFER_SRC_BIT) || k[0]>=im.levels || !k[1] || k[1]>im.levels-k[0]){full_missing(r.role,"image-samples-layout-usage-or-mips");return;}
    const bool volume=im.create.imageType==VK_IMAGE_TYPE_3D;
    const bool slices=volume && k[5]!=VK_IMAGE_VIEW_TYPE_3D;
    if(!k[3] || (!volume && (k[2]>=im.layers || k[3]>im.layers-k[2])) || (volume && !slices && (k[2] || k[3]!=1))){full_missing(r.role,"image-layers");return;}
    for(uint32_t m=k[0];m<k[0]+k[1];++m){
        const uint32_t w=std::max(1u,im.width>>m),h=std::max(1u,im.height>>m),depth=std::max(1u,im.depth>>m);
        if(slices && (k[2]>=depth || k[3]>depth-k[2])){full_missing(r.role,"volume-slice-range");continue;}
        for(uint32_t l=k[2];l<k[2]+k[3];++l)for(uint32_t aspect:{1u,2u,4u})if(k[6]&aspect){
            XbgCaptureLayout layout{};uint32_t z=volume&&!slices?depth:1;
            std::string label="full-g"+std::to_string(capture.events)+"-"+phase+"-"+r.role+"-m"+std::to_string(m)+"-l"+std::to_string(l)+"-a"+std::to_string(aspect);
            if(!xbg_capture_layout(uint32_t(im.fmt),aspect,w,h,z,im.bpp,256ull*1024*1024,layout)){full_missing(label,"unsupported-or-overflow-layout");continue;}
            std::vector<uint64_t> identity{capture.events,uint64_t(im.image),im.source.serial,m,l,aspect,uint64_t(slices),z};
            // Phase is part of identity; attachments before/after are never
            // deduplicated by content_version (marked before create_pass).
            for(const char *p=phase;*p;++p)identity.push_back(uint8_t(*p));
            auto prior=full_capture.saved_images.find(identity);
            if(prior!=full_capture.saved_images.end()){capture_log("FULL_IMAGE_REF event=%u phase=%s role=%s mip=%u layer=%u aspect=%u label=%s",capture.events,phase,r.role.c_str(),m,l,aspect,prior->second.c_str());continue;}
            if(!full_reserve(layout.bytes,label))continue;
            auto dst=std::make_shared<OwnedIndirectBuffer>(size_t(layout.bytes));
            VkImageLayout saved=im.layout;im.transition(cmd,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
            VkBufferImageCopy region{};region.imageSubresource={aspect,m,volume?0u:l,1};region.imageOffset.z=slices?int32_t(l):0;region.imageExtent={w,h,z};
            vkCmdCopyImageToBuffer(cmd,im.image,im.layout,dst->view.buffer,1,&region);full_host_barrier(cmd,dst->view);im.transition(cmd,saved);
            capture_log("FULL_IMAGE_COPY event=%u phase=%s role=%s label=%s serial=%llu image=%p format=%u viewFormat=%u samples=%u aspect=%u mip=%u layer=%u z=%d width=%u height=%u depth=%u block=%u/%u/%u rowBytes=%llu blockRows=%llu bytes=%llu layout=%u version=%llu writer=%llu slotGeneration=%llu",
                capture.events,phase,r.role.c_str(),label.c_str(),(unsigned long long)im.source.serial,(void*)im.image,unsigned(im.fmt),k[4],unsigned(im.samples),aspect,m,l,region.imageOffset.z,w,h,z,layout.block_width,layout.block_height,layout.block_bytes,(unsigned long long)layout.row_bytes,(unsigned long long)layout.block_rows,(unsigned long long)layout.bytes,unsigned(saved),(unsigned long long)im.content_version,(unsigned long long)im.provenance_writer,(unsigned long long)slot_serial);
            full_capture.pending.push_back({dst,label,0,size_t(layout.bytes),capture.events});full_capture.saved_images.emplace(std::move(identity),label);++full_capture.queued;
        }
    }
}
void full_attachments(VkCommandBuffer cmd,Pass &pass,const char *phase){
    for(int i=0;i<9;i++){
        const tex_t *t=i==8?state.rt.depth:(i<state.rt.n?state.rt.color[i]:nullptr);if(!t)continue;
        auto it=images.find(t->serial);if(it==images.end()){full_missing("attachment","image-not-found");continue;}Image &im=*it->second;
        if(std::find(pass.images.begin(),pass.images.end(),&im)==pass.images.end())continue;
        const bool has=i==8?state.rt.has_dview:state.rt.has_cview[i];const view_t *v=has?(i==8?&state.rt.dview:&state.rt.cview[i]):nullptr;
        FullImageRequest r;if(full_image_request(im,im.view(v,true),i==8?"depth-stencil":"color"+std::to_string(i),false,r))full_image_copy(cmd,r,phase);
    }
}
bool full_draw_begin(int count,unsigned instances,unsigned base_instance){
    if(!probe_full())return false;auto &f=full_capture;f.target=false;f.buffers.clear();f.images.clear();
    if(f.family==airship_attachment_capture)return true;
    unsigned pair=0;
    if(f.family==airship_buffer_capture){
        if(!state.shader[0] || count!=96)return true;
        const auto &vs=state.shader[0]->key;
        if(vs=="a4554215780cb394" && !state.shader[4])pair=(f.seen&1u)?2u:1u;
        if(vs=="11320c7ea662abd3" && state.shader[4]){
            const auto &fs=state.shader[4]->key;
            if(fs=="15431b99fed6f8df")pair=4u;
            if(fs=="315e42b14f3180ca")pair=8u;
        }
    }else if(state.shader[0] && state.shader[4]){
        pair=full_shader_pair(state.shader[0]->key,state.shader[4]->key,f.family);
    }
    if(!pair || (f.seen&pair))return true;
    f.seen|=pair;++f.selected;f.target=true;++probe.groups;probe.draws=0;capture.events=probe.groups;
    capture_log("FULL_DRAW event=%u family=%u pair=%u frame=%llu submit=%llu globalDraw=%llu slotGeneration=%llu slot=%u command=%p count=%d instances=%u baseInstance=%u copiesBeforeDraw=1 copiesAfterDraw=1 waitAtPresentOnly=1",
        capture.events,f.family,pair,(unsigned long long)capture.frame,(unsigned long long)(stats.submissions.load()+1),(unsigned long long)(stats.draws.load()+1),(unsigned long long)slot_serial,slot_index,(void*)slots[slot_index].cmd,count,instances,base_instance);
    if(f.family==airship_buffer_capture)return false;
    for(unsigned s=0;s<5;s++)if(state.shader[s]){const Shader &shader=*state.shader[s];
        std::string label="full-g"+std::to_string(capture.events)+"-shader-s"+std::to_string(s);
        capture_log("FULL_SHADER event=%u stage=%u key=%s module=%p words=%zu label=%s source=exact-vkCreateShaderModule-input",capture.events,s,shader.key.c_str(),(void*)shader.module,shader.probe_words.size(),label.c_str());
        if(shader.probe_words.empty())full_missing(label,"actual-module-bytes-not-retained");
        else{capture.active=true;capture_data(label.c_str(),shader.probe_words.data(),shader.probe_words.size()*4);capture.active=false;}
    }return false; // existing native state logger also records this target
}
void full_airship_roi(VkCommandBuffer command,Image &im,bool depth,unsigned mip,unsigned layer,const std::string &role){
    auto &f=full_capture;
    const auto aspect=depth?VK_IMAGE_ASPECT_DEPTH_BIT:VK_IMAGE_ASPECT_COLOR_BIT;
    if(im.create.imageType!=VK_IMAGE_TYPE_2D || mip>=im.levels || layer>=im.layers ||
       im.samples!=VK_SAMPLE_COUNT_1_BIT || im.layout==VK_IMAGE_LAYOUT_UNDEFINED ||
       !(im.usage&VK_IMAGE_USAGE_TRANSFER_SRC_BIT) || !(im.aspects&aspect)){
        full_missing(role,"attachment-subresource");
        return;
    }
    const auto w=std::max(1u,im.width>>mip),h=std::max(1u,im.height>>mip);
    if(w<960 || h<500)return;
    // The cliff is just to the left of the center of the game viewport.
    // Capture a surrounding area, leaving the rest of each attachment untouched.
    const auto x=w*3/20,y=h/10,cw=w/5,ch=h/5;
    XbgCaptureLayout layout{};
    if(!xbg_capture_layout(uint32_t(im.fmt),aspect,cw,ch,1,im.bpp,8ull*1024*1024,layout) ||
       layout.block_width!=1 || layout.block_height!=1){
        full_missing(role,"attachment-format");
        return;
    }
    std::string label="pass-g"+std::to_string(capture.events)+"-"+role;
    if(!full_reserve(layout.bytes,label))return;
    auto dst=std::make_shared<OwnedIndirectBuffer>(size_t(layout.bytes));
    const auto original=im.layout;
    im.transition(command,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
    VkBufferImageCopy copy{};
    copy.imageSubresource={aspect,mip,layer,1};
    copy.imageOffset={int32_t(x),int32_t(y),0};
    copy.imageExtent={cw,ch,1};
    vkCmdCopyImageToBuffer(command,im.image,im.layout,dst->view.buffer,1,&copy);
    full_host_barrier(command,dst->view);
    im.transition(command,original);
    capture_log("AIRSHIP_ATTACHMENT event=%u role=%s label=%s serial=%llu image=%p fmt=%u aspect=%u mip=%u layer=%u width=%u height=%u x=%u y=%u w=%u h=%u bpp=%u",
        capture.events,role.c_str(),label.c_str(),(unsigned long long)im.source.serial,(void*)im.image,
        unsigned(im.fmt),unsigned(aspect),mip,layer,w,h,x,y,cw,ch,layout.block_bytes);
    f.pending.push_back({dst,label,0,size_t(layout.bytes),capture.events});
    ++f.queued;
}
void full_airship_depth_boundary(VkCommandBuffer cmd,const Pass &pass,unsigned boundary){
    auto &f=full_capture;
    if(!probe_full() || f.issued || !state.rt.depth)return;
    auto found=images.find(state.rt.depth->serial);
    if(found==images.end() || std::find(pass.images.begin(),pass.images.end(),found->second.get())==pass.images.end())
        return;
    const unsigned previous_event=capture.events;
    const unsigned previous_draws=open_pass.draws;
    end_open_pass();
    capture.events=82;
    capture_log("AIRSHIP_DEPTH_BOUNDARY event=%u frame=%llu boundary=%u precedingDraws=%u vs=%s fs=%s",
        capture.events,(unsigned long long)capture.frame,boundary,previous_draws,
        state.shader[0]?state.shader[0]->key.c_str():"none",state.shader[4]?state.shader[4]->key.c_str():"none");
    const auto *view=state.rt.has_dview?&state.rt.dview:nullptr;
    const unsigned mip=view && view->set_levels?view->base_level:0;
    const unsigned layer=view && view->set_layers?view->min_layer:0;
    const auto queued=f.queued;
    full_airship_roi(cmd,*found->second,true,mip,layer,"depth");
    if(f.queued!=queued)f.issued=1;
    capture.events=previous_event;
}
void full_airship_pass_end(const OpenPass &pass,unsigned terrain){
    if(!probe_full() || full_capture.family!=airship_attachment_capture || !pass.draws)return;
    constexpr unsigned max_passes=80;
    auto &f=full_capture;
    if(!f.depth_prefix_closed && pass.images.size()==1 && pass.depth_attached &&
       pass.images[0]->width>=960 && pass.images[0]->height>=500){
        f.depth_prefix_closed=true;
        if(f.attachment_pass==166){
            const unsigned previous_event=capture.events;
            capture.events=83;
            for(unsigned i=0;i<f.patch_texels.size();++i){
                const auto &input=f.patch_texels[i];
                const auto role="patch-b"+std::to_string((i+1)*6);
                capture_log("AIRSHIP_PATCH_TEXEL event=%u binding=%u guest=%#llx bytes=%llu fmt=%u binds=%u alternates=%u",
                    capture.events,(i+1)*6,(unsigned long long)input.guest,(unsigned long long)input.bytes,
                    unsigned(input.format),input.binds,input.alternates);
                if(!input.binds || input.bytes>8u*1024u*1024u){full_missing(role,"patch-texel-untracked-or-too-large");continue;}
                full_buffer_copy(pass.cmd,{input.buffer,input.offset,input.bytes,full_buffer_extent(input.buffer),role,false},"actual");
            }
            capture.events=previous_event;
        }
        if(f.attachment_pass==167){
            const unsigned previous_event=capture.events;
            capture.events=83;
            for(unsigned i=0;i<f.patch_ranges.size();++i){
                const auto binding=(i+1)*6;
                const auto &ranges=f.patch_ranges[i];
                if(ranges.empty())full_missing("patch-b"+std::to_string(binding),"no-texel-ranges");
                for(unsigned j=0;j<ranges.size();++j){
                    const auto &input=ranges[j];
                    const auto role="patch-b"+std::to_string(binding)+"-r"+std::to_string(j);
                    capture_log("AIRSHIP_PATCH_RANGE binding=%u range=%u guest=%#llx bytes=%llu fmt=%u binds=%u",
                        binding,j,(unsigned long long)input.guest,(unsigned long long)input.bytes,unsigned(input.format),input.binds);
                    if(input.bytes>1024u*1024u){full_missing(role,"patch-range-too-large");continue;}
                    full_buffer_copy(pass.cmd,{input.buffer,input.offset,input.bytes,full_buffer_extent(input.buffer),role,false},"actual");
                }
            }
            if(f.patch_images.empty())full_missing("patch-b24","no-height-views");
            for(const auto &image:f.patch_images)full_airship_height_copy(pass.cmd,image);
            capture.events=previous_event;
        }
        if(f.attachment_pass==168){
            const unsigned previous_event=capture.events;
            capture.events=83;
            for(unsigned kind=0;kind<f.patch_geometry.size();++kind){
                const auto &ranges=f.patch_geometry[kind];
                if(ranges.empty())full_missing("patch-geometry","range-not-bound");
                for(unsigned j=0;j<ranges.size();++j){
                    const auto &input=ranges[j];
                    const auto role="patch-geometry-"+std::to_string(kind)+"-r"+std::to_string(j);
                    if(input.bytes>1024u*1024u){full_missing(role,"patch-geometry-too-large");continue;}
                    full_buffer_copy(pass.cmd,{input.buffer,input.offset,input.bytes,full_buffer_extent(input.buffer),role,false},"actual");
                }
            }
            capture.events=previous_event;
        }
    }
    if(f.selected>=max_passes)return;
    bool logged=false;
    for(int i=0;i<=8;i++){
        const bool depth=i==8;
        const tex_t *texture=depth?pass.rt.depth:(i<pass.rt.n?pass.rt.color[i]:nullptr);
        if(!texture)continue;
        auto found=images.find(texture->serial);
        if(found==images.end())continue;
        auto &im=*found->second;
        if(im.width<960 || im.height<500 || std::find(pass.images.begin(),pass.images.end(),&im)==pass.images.end())
            continue;
        if(!logged){
            capture.events=++f.selected;
            f.seen|=terrain;
            logged=true;
            capture_log("AIRSHIP_PASS event=%u frame=%llu generation=%llu draws=%u terrain=%u depth_write=%u",
                capture.events,(unsigned long long)capture.frame,(unsigned long long)pass.gen,
                pass.draws,terrain,unsigned(pass.depth_writes));
        }
        const auto attachment_pass=f.attachment_pass>=165?1u:f.attachment_pass;
        if(f.selected!=attachment_pass)continue;
        const view_t *view=depth?(pass.rt.has_dview?&pass.rt.dview:nullptr):(pass.rt.has_cview[i]?&pass.rt.cview[i]:nullptr);
        const unsigned mip=view && view->set_levels?view->base_level:0;
        const unsigned layer=view && view->set_layers?view->min_layer:0;
        const auto role=depth?"depth":"color"+std::to_string(i);
        const auto queued=f.queued;
        full_airship_roi(pass.cmd,im,depth,mip,layer,role);
        if(f.queued!=queued)f.issued=1;
    }
}
void full_before_draw(VkCommandBuffer cmd,Pass &pass){
    if(!probe_full_target())return;++full_capture.issued;end_open_pass();
    capture_log("FULL_PASS event=%u pass=%p framebuffer=%p width=%u height=%u layers=%u samples=%u attachmentCount=%zu diagnosticBreak=store-load-copy canonicalState=original-api-stream",capture.events,(void*)pass.pass,(void*)pass.framebuffer,pass.width,pass.height,pass.layers,unsigned(pass.samples),pass.images.size());
    for(const auto &r:full_capture.buffers)full_buffer_copy(cmd,r,"input");
    for(const auto &r:full_capture.images)full_image_copy(cmd,r,"input");
    if(full_capture.family!=airship_buffer_capture)full_attachments(cmd,pass,"before");
}
void full_after_draw(Pass &pass){
    if(!probe_full_target())return;
    if(full_capture.family==airship_buffer_capture){full_capture.target=false;full_capture.buffers.clear();return;}
    end_open_pass();VkCommandBuffer cmd=slots[slot_index].cmd;
    full_attachments(cmd,pass,"after");
    for(const auto &r:full_capture.buffers)if(r.writable)full_buffer_copy(cmd,r,"after-storage");
    for(const auto &r:full_capture.images)if(r.writable)full_image_copy(cmd,r,"after-storage");
    full_capture.target=false;full_capture.buffers.clear();full_capture.images.clear();
}
void full_present(Image &present){
    auto &f=full_capture;f.target=false;
    if(f.family==airship_attachment_capture){
        end_open_pass();
        airship_pass_capture=false;
        airship_pass_terrain=0;
        capture.events=81; // independent of the number of intermediate passes
        capture_log("AIRSHIP_FINAL frame=%llu requestedPass=%u observedPasses=%u",
            (unsigned long long)capture.frame,f.attachment_pass,f.selected);
        const auto queued=f.queued;
        full_airship_roi(recording_slot().cmd,present,false,0,0,"present");
        if(f.queued==queued)full_missing("present","final-region-not-captured");
    }
    // Present hasn't acquired Commands/transient descriptors yet.
    if(!f.pending.empty()){
        end_open_pass();gpu_sync(perf.sync_readback);unsigned saved_event=capture.events;
        for(auto &r:f.pending){r.owned->view.invalidate();capture.events=r.event;unsigned errors=capture.errors;
            // A capture layer may protect mapped shadow pages to track CPU reads.
            // fwrite can hand those pages directly to write(2), which cannot
            // service a userspace page-guard fault. Read after the existing fence
            // and invalidate into ordinary heap memory before crossing into I/O.
            std::vector<uint8_t> bytes(r.bytes);
            memcpy(bytes.data(),static_cast<const uint8_t*>(r.owned->view.mapped)+r.offset,r.bytes);
            capture.active=true;capture_data(r.label.c_str(),bytes.data(),bytes.size());capture.active=false;
            if(errors==capture.errors)++f.written;
        }capture.events=saved_event;f.pending.clear();f.reserved=0;
    }
    const bool airship=f.family==airship_buffer_capture;
    const bool attachments=f.family==airship_attachment_capture;
    const bool targets_complete=attachments?(!f.attachment_pass || f.issued==1):airship?f.seen==15 && f.issued==4 && f.compute_seen==15 && f.compute_issued==4
                                                     :f.seen==3 && f.issued==2;
    if(airship){
        if(!targets_complete)full_missing("airship","terrain-draw-or-compute-not-captured");
        capture_log("FULL_COMPUTE_END seen=%u issued=%u",f.compute_seen,f.compute_issued);
    }else if(attachments){
        if(!targets_complete)full_missing("attachment","requested-pass-not-captured");
    }else if(f.seen!=3)full_missing("pair","pre-or-color-not-selected");
    if(FILE *file=capture.output();file && ferror(file)){++capture.errors;clearerr(file);}
    capture_log("FULL_END family=%u selected=%u issued=%u pairMask=%u queued=%u written=%u missing=%u ioErrors=%u nativeReadbackComplete=%u replayAgreement=NOT_CHECKED presentedSerial=%llu",
        f.family,f.selected,f.issued,f.seen,f.queued,f.written,f.missing,capture.errors,unsigned(targets_complete && f.queued && f.queued==f.written && !f.missing && !capture.errors),(unsigned long long)present.source.serial);
}
